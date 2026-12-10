# Báo cáo phân tích codebase Backend SmartRec

**Phạm vi:** Java Spring Boot backend trong repository tại thời điểm 01-12-2026. Báo cáo dựa trên source và cấu hình hiện có; không chạy ứng dụng, không kết nối cơ sở dữ liệu và không phân tích implementation Python của AI Engine.

## 1. Executive Summary

SmartRec Backend hiện là ứng dụng Spring Boot 3.1.5, Java 17, dùng Spring MVC, Spring Data JPA/Hibernate và PostgreSQL. Code tổ chức theo các package `controller`, `service`, `service.impl`, `repository`, `entity`, `model.dto`, `config`, `security`, `exception`, `enums` và `util`. Các lớp Controller gọi Service; Repository truy cập entity qua JPA. Không thấy package mapper riêng.

Backend xác thực REST bằng JWT stateless và Spring Security; có các API xử lý upload, meeting, transcript, job, export, audit và share link. PostgreSQL lưu dữ liệu nghiệp vụ và trạng thái job; Redis được dùng cho upload session/chunk và một số dữ liệu tạm. File được xử lý qua MinIO. Backend gửi job đến AI Engine qua HTTP POST, có PostgreSQL outbox để lưu lần dispatch và callback/heartbeat để cập nhật trạng thái. Java source không triển khai Redis/Celery queue cho AI job.

Các điểm cấu hình đã xác minh: `hibernate.ddl-auto=update`, SQL initialization `always`, các migration SQL thủ công trong thư mục `migrations/`, không có Flyway/Liquibase trong `pom.xml`; global handler dùng `ErrorResponseDTO` cho các exception được xử lý tại đây. Một số controller cũng trả status-only response hoặc ném `ResponseStatusException`. Không tìm thấy cấu hình formatter/linter chuyên biệt. Git hiện ở branch `totalTokens`. Worktree đã có các thay đổi sẵn trong năm tài liệu `docs/database/*`; báo cáo này không chỉnh sửa các tệp đó.

## 2. Backend Directory Structure

```text
src/
├── main/
│   ├── java/com/example/smartrec/
│   │   ├── SmartRecApplication.java
│   │   ├── config/       # SecurityConfig, RedisConfig, MinioConfig, AIEngineConfig, WebSocketConfig...
│   │   ├── controller/   # REST controllers, WebSocketProgress
│   │   ├── entity/       # JPA entities và một số trạng thái entity
│   │   ├── enums/        # JobStatus, PipelineStage, ShareLinkStatus...
│   │   ├── exception/    # GlobalExceptionHandler, ErrorResponseDTO, custom exceptions
│   │   ├── model/
│   │   │   └── dto/      # Request, response, callback và progress DTO
│   │   ├── repository/   # Spring Data repositories
│   │   ├── security/     # JWT filter/service và STOMP interceptor
│   │   ├── service/      # Service interfaces cùng một số service trực tiếp
│   │   │   └── impl/     # Service implementations, schedulers, dispatchers
│   │   └── util/         # MediaUploadPolicy
│   └── resources/
│       ├── application.yml
│       ├── schema.sql
│       └── fonts/
├── test/java/com/example/smartrec/
│   ├── controller/
│   ├── repository/
│   ├── security/
│   ├── service/
│   │   └── impl/
│   └── util/
└── migrations/           # SQL scripts đặt tên theo ngày/chức năng
```

Các class tiêu biểu đang có gồm `JobController`, `MeetingController`, `UploadController`; interfaces như `JobService`, `MeetingService`; implementations như `JobServiceImpl`, `MeetingServiceImpl`; và DTO nằm dưới `model/dto`. Các file cấu hình ngoài Java gồm `pom.xml`, `application.yml`, `schema.sql`, `docker-compose*.yml` và `.gitignore`. Không thấy package `mapper`, `utils` (package thực tế là `util`), hay `dto` ở cùng cấp với `controller`.

## 3. Technology Stack

| Technology | Version/configuration xác định được | Sử dụng thực tế / trạng thái |
|---|---|---|
| Java | 17 (`java.version`, compiler source/target) | Đang cấu hình cho build |
| Spring Boot | 3.1.5 | Framework; parent Maven quản lý các dependency Spring Boot |
| Spring Web MVC | Version do Spring Boot parent quản lý | Đang dùng cho REST controllers và `RestTemplate` |
| Spring Data JPA / Hibernate | Version do parent quản lý; Hibernate không pin riêng trong `pom.xml` | Đang dùng cho entities/repositories |
| PostgreSQL | `postgres:15-alpine` trong `docker-compose.yml`; JDBC version không khai báo riêng | Đang cấu hình datasource và driver `org.postgresql.Driver` |
| Redis | `redis:7-alpine` trong `docker-compose.yml`; starter version do parent quản lý | Đang dùng trong backend cho upload session/chunk và dữ liệu tạm; không phải queue job của Java backend |
| MinIO | Image `ghcr.io/coollabsio/minio:latest` trong Compose, không pin version | Đang dùng qua MinIO SDK để lưu/đọc object và presigned URL |
| Spring Security | Version do parent quản lý | Đang dùng, stateless filter chain |
| JJWT | 0.11.5 (`jjwt-api`, `jjwt-impl`, `jjwt-jackson`) | Đang dùng cho JWT |
| Lombok | Property khai báo hai lần: 1.18.34 rồi 1.18.44; giá trị cuối là **1.18.44** | Đang dùng; cũng là annotation processor trong Maven compiler plugin |
| Apache POI | `poi-ooxml` 6.0.0 | Đang dùng cho Word export |
| Apache PDFBox | 3.0.8 | Đang dùng cho PDF export |
| Spring WebSocket | Version do parent quản lý | Đang dùng với STOMP/simple broker để phát job progress |
| Springdoc OpenAPI | 2.2.0 | Dependency và OpenAPI annotations được dùng trong controllers/DTO |
| Google API Client | 2.8.1 | Đang dùng để xác thực Google ID token |
| Hypersistence Utils Hibernate 6.2 | 3.5.1 | Được khai báo; không tìm thấy import trực tiếp trong Java source. Entity JSONB hiện dùng Hibernate `@JdbcTypeCode(SqlTypes.JSON)` |
| Spring Boot Validation | Version do parent quản lý | Đang dùng với Jakarta Bean Validation và `@Valid` |
| Spring Boot Test / Spring Security Test | Version do parent quản lý, scope `test` | Khai báo cho test source; không chạy test trong lần phân tích này |
| Flyway / Liquibase | Không khai báo | Không tìm thấy trong project |

`pom.xml` khai báo thêm các dependency quan trọng nêu trên nhưng không gán version riêng cho phần Spring do BOM của Spring Boot parent quản lý. `docker-compose.yml` là bằng chứng phiên bản image PostgreSQL/Redis; không suy ra version từ dependency Maven. MinIO dùng tag `latest`, vì vậy không có version cố định để báo cáo.

## 4. Backend Architecture

### 4.1. Các layer và luồng request

Kiến trúc thực tế là ứng dụng Spring Boot theo các package/layer Controller → Service → Repository → Entity/JPA → PostgreSQL. Service có interface và implementation ở nhiều chức năng, nhưng không hoàn toàn đồng nhất: một số service/class nằm trực tiếp dưới `service/`, còn implementation thường nằm trong `service/impl/`. Backend gọi MinIO và Redis từ Service. Request REST đi qua Spring Security filter chain trước khi tới controller.

```mermaid
flowchart TD
    Client --> Security[Spring Security / JWT filter]
    Security --> Controller[REST Controller]
    Controller --> Service[Service]
    Service --> Repository[Spring Data Repository]
    Repository --> JPA[Hibernate / JPA]
    JPA --> PostgreSQL[(PostgreSQL)]
    Service --> Redis[(Redis: upload session/chunk và dữ liệu tạm)]
    Service --> MinIO[(MinIO object storage)]
    Service --> Outbox[(Job dispatch outbox trong PostgreSQL)]
    Outbox --> Dispatcher[Scheduled outbox dispatcher]
    Dispatcher -->|HTTP POST + X-Internal-Token| AIEngine[AI Engine endpoint]
    AIEngine -->|HTTP callback / heartbeat| Controller
    Service --> Progress[Progress event sau commit]
    Progress --> STOMP[WebSocket STOMP simple broker]
    STOMP --> Client
```

### 4.2. Authentication, authorization, transaction và xử lý nền

- REST chain trong `SecurityConfig` tắt CSRF, form login và HTTP Basic; session policy là `STATELESS`. `JwtAuthenticationFilter` đọc Bearer token, xác minh token và tra user/token version. Guest JWT được giới hạn vào public share routes và kiểm tra trạng thái/expiry của share link.
- Các route được permit/authenticate cụ thể trong `SecurityConfig`; các callback nội bộ được permit ở filter chain nhưng controller kiểm tra `X-Internal-Token`. WebSocket STOMP có interceptor riêng để xác thực CONNECT và kiểm soát SEND/SUBSCRIBE.
- Transaction được khai báo theo method trong service bằng `@Transactional`/`@Transactional(readOnly=true)`, không thấy một transaction boundary toàn ứng dụng. Tạo job lưu job, stage và outbox trong luồng transaction của `JobServiceImpl`.
- `AsyncConfig` khai báo `ThreadPoolTaskExecutor` (`core=4`, `max=8`, `queueCapacity=100`, prefix `file-task-`). Các scheduler dùng `@Scheduled` cho job dispatch/reconcile, watchdog và cleanup. `JobProgressEventListenerImpl` phát event sau commit; WebSocket publisher dùng STOMP broker cấu hình trong `WebSocketConfig`.
- Không tìm thấy `@EnableAsync` hoặc method `@Async`; do đó cấu hình executor tồn tại nhưng việc sử dụng executor qua Spring `@Async` không được xác minh từ source.
- File upload dùng MinIO; upload nhiều phần theo dõi session/chunk trong Redis và dữ liệu upload bền vững có entity PostgreSQL. Thời lượng multipart được cấu hình tối đa 2GB trong `application.yml`.

### 4.3. Job processing và AI communication

`JobServiceImpl.createJob()` tạo `Job`, `JobStage` cho từng `PipelineStage`, cập nhật meeting rồi thêm `JobDispatchOutbox`. `JobDispatchOutboxDispatcher` định kỳ đọc tối đa 100 record chờ và gọi `JobQueueServiceImpl`, vốn gửi `POST /internal/jobs/{jobId}/enqueue` tới AI Engine với `X-Internal-Token`. HTTP timeout trong dispatcher client là connect 5 giây/read 10 giây. Khi lỗi dispatch, `availableAt` được dời theo exponential backoff, tối đa 60 giây; không thấy DLQ riêng cho outbox.

Worker báo heartbeat/callback về `/jobs/{jobId}/heartbeat` và `/jobs/{jobId}/callback`; callback mang `X-Execution-Id` và `X-Internal-Token`. Backend kiểm tra execution lease, cập nhật trạng thái job/stage, retry theo `job.max-retry` (mặc định 5 trong YAML) rồi chuyển job sang `DLQ` khi cạn lượt. Callback AI result và usage có các endpoint nội bộ riêng. STT cũng có luồng HTTP/callback riêng (`/internal/stt/callback`).

Backend có Redis client và Redis upload-session service, nhưng không có Redis channel/key, Celery client, worker consumer hay message DTO làm queue AI job trong Java source. `docker-compose.yml` cấu hình AI Engine/Celery dùng Redis ở phía dịch vụ ngoài; chi tiết đó không được coi là implementation của Backend Java.

| Thành phần | Implementation thực tế | Vị trí |
|---|---|---|
| Queue backend job | PostgreSQL outbox + scheduler; dispatch bằng HTTP | `entity/JobDispatchOutbox.java`, `service/impl/JobDispatchOutboxDispatcher.java`, `service/impl/JobQueueServiceImpl.java` |
| Redis queue/channel/key của Backend | Không tìm thấy cho AI job | `config/RedisConfig.java` và `service/impl/UploadSessionRedisServiceImpl.java` cho thấy Redis use-case khác |
| HTTP enqueue endpoint | `POST /internal/jobs/{jobId}/enqueue` | `service/impl/JobQueueServiceImpl.java` |
| Callback endpoint | `POST /jobs/{jobId}/callback`; header execution id + internal token | `controller/JobController.java` |
| Heartbeat endpoint | `POST /jobs/{jobId}/heartbeat` | `controller/JobController.java` |
| STT callback endpoint | `POST /internal/stt/callback` | `controller/SttCallbackController.java` |
| LLM HTTP endpoints | Paths cấu hình `/api/v1/internal/llm/prepare`, `/generate`, `/validate` theo mặc định YAML | `service/LocalLLMAdapterClient.java`, `config/AIEngineConfig.java` |
| Message DTO | `WorkerCallbackRequest`, `SttResultRequest`, các LLM contracts; enqueue body không có payload DTO riêng (request body rỗng trong client) | `model/dto/WorkerCallbackRequest.java`, `model/dto/SttResultRequest.java`, `model/dto/InternalLLMContracts.java` |
| Retry | Outbox exponential backoff; job/stage retry qua state machine và `job.max-retry` | `service/impl/JobDispatchOutboxDispatcher.java`, `service/impl/JobServiceImpl.java` |
| DLQ | Trạng thái job `DLQ` sau retry; không thấy dead-letter queue Redis phía Backend | `enums/JobStatus.java`, `service/impl/JobServiceImpl.java` |
| Progress | DB-backed job progress và STOMP `/topic/jobs/{jobId}` | `service/impl/JobProgressPublisherServiceImpl.java`, `config/WebSocketConfig.java` |

```mermaid
sequenceDiagram
    participant API as Backend API
    participant DB as PostgreSQL
    participant D as Outbox Dispatcher
    participant AI as AI Engine / Worker
    participant WS as STOMP broker
    API->>DB: Transaction: Job + JobStage + outbox
    D->>DB: Đọc outbox đang chờ
    D->>AI: HTTP POST /internal/jobs/{id}/enqueue
    AI->>API: HTTP heartbeat / callback với execution id
    API->>DB: Cập nhật Job, JobStage, kết quả
    API->>WS: Phát progress sau commit
```

## 5. Controller - Service - DTO Examples

| Component | Class | Package | Trách nhiệm |
|---|---|---|---|
| Controller | `JobController` | `com.example.smartrec.controller` | REST API tạo/đọc/điều khiển job, nhận heartbeat/callback |
| Service interface | `JobService` | `com.example.smartrec.service` | Contract nghiệp vụ job |
| Service implementation | `JobServiceImpl` | `com.example.smartrec.service.impl` | Tạo job/stage/outbox, xử lý state, callback và retry |
| Request DTO | `CreateJobRequest` | `com.example.smartrec.model.dto` | Request tạo job, gồm `mediaFileId` |
| Response DTO | `JobResponse` | `com.example.smartrec.model.dto` | Trạng thái và metadata job trả về API |
| Repository | `JobRepository` | `com.example.smartrec.repository` | Truy vấn/lưu entity `Job` |

Trích đoạn nguyên văn từ code:

```java
@RestController
@RequestMapping("/jobs")
@RequiredArgsConstructor
public class JobController {
    private final JobService jobService;

    @PostMapping
    public ResponseEntity<JobResponse> createJob(
            @RequestBody CreateJobRequest request) {
        return ResponseEntity.ok(jobService.createJob(request));
    }
}
```

```java
if (request == null || request.getMediaFileId() == null) {
    throw new BusinessException(
            HttpStatus.BAD_REQUEST,
            "INVALID_REQUEST",
            "mediaFileId không được để trống");
}
```

```java
@Getter
@Data
@AllArgsConstructor
@NoArgsConstructor
public class CreateJobRequest {
    private UUID mediaFileId;
}
```

Nguồn: `controller/JobController.java`, `service/JobService.java`, `service/impl/JobServiceImpl.java`, `model/dto/CreateJobRequest.java`, `model/dto/JobResponse.java`, `repository/JobRepository.java`. Đoạn service trích nguyên khối kiểm tra đầu vào trong implementation hiện tại.

## 6. Exception Handling

### 6.1. Kiến trúc và response

`GlobalExceptionHandler` dùng `@RestControllerAdvice`. Với `BusinessException`, response lấy `code`, `message`, `detail` và HTTP status từ exception. `ResourceNotFoundException` trả HTTP 404; `MinioOperationException` dùng status/code/message của exception. Các lỗi validation, body JSON không đọc được, thiếu parameter/header/part, upload quá lớn và lỗi tổng quát có handler riêng.

Response DTO thực tế:

```json
{
  "code": "...",
  "message": "...",
  "detail": [],
  "timestamp": "..."
}
```

`timestamp` có kiểu `LocalDateTime`; không có field `error` hay format timestamp cố định khác trong DTO. `detail` là `List<String>`. Validation field errors được ghép thành chuỗi `field: message`. Exception không được handler cụ thể bắt sẽ được log ở mức error và trả `INTERNAL_SERVER_ERROR`/500 với detail rỗng.

### 6.2. Error code cố định tại global handler

| Error code | Message/ý nghĩa trong handler | HTTP status | Vị trí |
|---|---|---:|---|
| `INVALID_CREDENTIALS` | Thông tin đăng nhập không đúng | 401 | `exception/GlobalExceptionHandler.java` |
| `VALIDATION_ERROR` | Dữ liệu không hợp lệ; gồm validation bean và unreadable JSON | 400 | Cùng file |
| Code lấy từ exception | `BusinessException` truyền message tại call site | Status của exception | Cùng file + từng throw site |
| Code lấy từ exception | `MinioOperationException` truyền message tại call site | Status của exception | Cùng file + custom exception |
| Code lấy từ exception | `ResourceNotFoundException` truyền message tại call site | 404 | Cùng file + custom exception |
| `ERR_FILE_TOO_LARGE` | File vượt dung lượng cho phép | 413 | Cùng file |
| `MISSING_PARAMETER` | Thiếu multipart part hoặc request parameter | 400 | Cùng file |
| `MISSING_REQUIRED_HEADER` | Thiếu request header bắt buộc | 400 | Cùng file |
| `INVALID_PARAMETER_FORMAT` | Giá trị parameter sai định dạng | 400 | Cùng file |
| `INTERNAL_SERVER_ERROR` | Lỗi hệ thống tổng quát | 500 | Cùng file |

Ngoài các code được global handler gán, source tạo `BusinessException` với code literal trực tiếp trong các service/controller; không có enum/registry tập trung. Có **194 code literal khác nhau** được phát hiện ở các `new BusinessException(...)`. HTTP status và message do throw site quyết định; cùng một code có thể được dùng ở nhiều vị trí/status. Để tránh coi các message động là một contract duy nhất, các code dưới đây được liệt kê nguyên tên, còn status/message cụ thể phải đối chiếu file được dẫn ở mục 12:

### 6.3 BusinessException codes khai báo trực tiếp

Bảng dưới đây được trích từ các constructor có code/status literal. Message hiển thị là phần literal đầu tiên; một số lời gọi nối thêm dữ liệu động. Các code có thể lặp ở nhiều throw site, khi đó các file được gộp cùng hàng.

| Code | HTTP status | Message literal tại throw site | Location |
|---|---:|---|---|
| `ACCOUNT_LOCKED` | `FORBIDDEN` | tài khoản đã bị khóa | `src/main/java/com/example/smartrec/service/impl/AuthServiceImpl.java` |
| `ACTIVE_JOB_EXISTS` | `CONFLICT` | Cuộc họp đang có một Job khác chưa kết thúc | `src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java` |
| `AI_ACTION_ITEM_INVALID` | `BAD_GATEWAY` | Action item thiếu title | `src/main/java/com/example/smartrec/service/impl/AIModelRouter.java` |
| `AI_ACTION_ITEM_INVALID` | `BAD_GATEWAY` | Mỗi action item phải có taskName dạng chuỗi | `src/main/java/com/example/smartrec/service/impl/AIResultServiceImpl.java` |
| `AI_ACTION_ITEM_INVALID` | `BAD_GATEWAY` | sourceRefs chứa transcript ID không hợp lệ | `src/main/java/com/example/smartrec/service/impl/AIResultServiceImpl.java` |
| `AI_ACTION_ITEM_INVALID` | `BAD_GATEWAY` | sourceRefs phải chứa chuỗi không rỗng | `src/main/java/com/example/smartrec/service/impl/AIResultServiceImpl.java` |
| `AI_ACTION_ITEM_INVALID` | `BAD_GATEWAY` | sourceRefs phải là một mảng chuỗi | `src/main/java/com/example/smartrec/service/impl/AIResultServiceImpl.java` |
| `AI_ACTION_ITEMS_INVALID` | `BAD_GATEWAY` | AI Result yêu cầu actionItems dạng array | `src/main/java/com/example/smartrec/service/impl/AIResultServiceImpl.java` |
| `AI_ACTION_ITEMS_INVALID` | `BAD_GATEWAY` | Meeting summary thiếu action_items array | `src/main/java/com/example/smartrec/service/impl/AIModelRouter.java` |
| `AI_CONTEXT_INVALID` | `CONFLICT` | Context không khớp Job hoặc thiếu Transcript | `src/main/java/com/example/smartrec/service/impl/AIModelRouter.java` |
| `AI_ENGINE_CONFIGURATION_INVALID` | `SERVICE_UNAVAILABLE` | Internal AI Engine URL is invalid | `src/main/java/com/example/smartrec/service/LocalLLMAdapterClient.java` |
| `AI_ENGINE_NOT_CONFIGURED` | `SERVICE_UNAVAILABLE` | Internal AI Engine configuration is incomplete | `src/main/java/com/example/smartrec/service/LocalLLMAdapterClient.java` |
| `AI_GENERATE_RESPONSE_INVALID` | `BAD_GATEWAY` | AI Engine trả contract không hợp lệ | `src/main/java/com/example/smartrec/service/impl/AIModelRouter.java` |
| `AI_JOB_NOT_FOUND` | `NOT_FOUND` | AI job not found | `src/main/java/com/example/smartrec/service/AiUsageIngestionService.java` |
| `AI_JOB_NOT_FOUND` | `NOT_FOUND` | Không tìm thấy Job cần inference | `src/main/java/com/example/smartrec/service/impl/AIModelRouter.java` |
| `AI_MEETING_ID_MISMATCH` | `CONFLICT` | Meeting không thuộc Job yêu cầu | `src/main/java/com/example/smartrec/service/impl/AIModelRouter.java` |
| `AI_MEETING_ID_MISMATCH` | `CONFLICT` | meetingId trong response không khớp với Job | `src/main/java/com/example/smartrec/service/impl/AIResultServiceImpl.java` |
| `AI_PREPARE_RESPONSE_INVALID` | `BAD_GATEWAY` | AI Engine trả contract không hợp lệ | `src/main/java/com/example/smartrec/service/impl/AIModelRouter.java` |
| `AI_PROCESSING_FAILED` | `BAD_GATEWAY` | AI Engine xử lý thất bại | `src/main/java/com/example/smartrec/service/impl/AIResponseValidatorImpl.java` |
| `AI_RESULT_FOR_TERMINAL_JOB` | `CONFLICT` | Không nhận kết quả cho Job đã kết thúc | `src/main/java/com/example/smartrec/service/impl/AIResultServiceImpl.java` |
| `AI_RETRY_INTERRUPTED` | `SERVICE_UNAVAILABLE` | Local inference retry bị gián đoạn | `src/main/java/com/example/smartrec/service/impl/AIModelRouter.java` |
| `AI_SOURCE_ALLOWLIST_INVALID` | `BAD_GATEWAY` | AI Engine source allowlist không khớp context đã xác minh | `src/main/java/com/example/smartrec/service/impl/AIModelRouter.java` |
| `AI_SOURCE_REFERENCE_DUPLICATE` | `BAD_GATEWAY` | AI Result chứa source reference bị lặp trong một claim | `src/main/java/com/example/smartrec/service/impl/AIModelRouter.java` |
| `AI_SOURCE_REFERENCE_UNKNOWN` | `BAD_GATEWAY` | AI Result chứa source reference không thuộc context | `src/main/java/com/example/smartrec/service/impl/AIModelRouter.java` |
| `AI_SOURCE_REFERENCES_INVALID` | `BAD_GATEWAY` | Source references phải là JSON array | `src/main/java/com/example/smartrec/service/impl/AIModelRouter.java` |
| `AI_STATUS_MISMATCH` | `BAD_REQUEST` | Successful AI result cannot carry an enrichment failure marker | `src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java` |
| `AI_STATUS_MISMATCH` | `BAD_REQUEST` | Trang thai AI Result va callback khong khop | `src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java` |
| `AI_SUMMARY_INVALID` | `BAD_GATEWAY` | Backend yêu cầu executive summary không rỗng | `src/main/java/com/example/smartrec/service/impl/AIModelRouter.java` |
| `AI_SUMMARY_INVALID` | `BAD_GATEWAY` | Summary phải là JSON object | `src/main/java/com/example/smartrec/service/impl/AIModelRouter.java` |
| `AI_USAGE_MEETING_MISMATCH` | `BAD_REQUEST` | Meeting does not belong to AI job | `src/main/java/com/example/smartrec/service/AiUsageIngestionService.java` |
| `AI_USAGE_SCOPE_REQUIRED` | `BAD_REQUEST` | Cần cung cấp Meeting và Job | `src/main/java/com/example/smartrec/service/AIUsageAnalyticsService.java` |
| `AI_VALIDATION_RESPONSE_INVALID` | `BAD_GATEWAY` | AI Engine validator trả contract không hợp lệ | `src/main/java/com/example/smartrec/service/impl/AIModelRouter.java` |
| `AMBIGUOUS_SPEAKER_HAS_IDENTITY` | `BAD_REQUEST` | Đoạn transcript mơ hồ không được gán một speaker duy nhất | `src/main/java/com/example/smartrec/service/impl/SttServiceImpl.java` |
| `BUCKET_NOT_FOUND` | `NOT_FOUND` | Bucket không tồn tại  | `src/main/java/com/example/smartrec/service/impl/MinioServiceImpl.java` |
| `CANCEL_NOT_REQUESTED` | `CONFLICT` | Job chưa có yêu cầu hủy | `src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java` |
| `CHECKSUM_CALCULATION_FAILED` | `INTERNAL_SERVER_ERROR` | Không thể tính checksum SHA-256 cho file | `src/main/java/com/example/smartrec/service/impl/FileChecksumServiceImpl.java` |
| `CHECKSUM_MISMATCH` | `BAD_REQUEST` | Chunk checksum dữ liệu không khớp | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `CHUNK_NOT_REGISTERED_AFTER_READY_TO_MERGE` | `CONFLICT` | Session đã đủ chunk nhưng chunk hiện tại chưa được ghi nhận | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `CHUNK_READ_ERROR` | `BAD_REQUEST` | Không thể đọc dữ liệu chunk | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `CONTEXT_ID_REQUIRED` | `BAD_REQUEST` | Thiếu meetingId/jobId | `src/main/java/com/example/smartrec/service/impl/ContextPayloadServiceImpl.java` |
| `CONTEXT_INVALID_SOURCE` | `CONFLICT` | Slide không thuộc Job | `src/main/java/com/example/smartrec/service/impl/ContextPayloadServiceImpl.java` |
| `CONTEXT_INVALID_SOURCE` | `CONFLICT` | Transcript không có provenance hợp lệ cho Job | `src/main/java/com/example/smartrec/service/impl/ContextPayloadServiceImpl.java` |
| `CONTEXTPAYLOAD_NOT_FOUND` | `NOT_FOUND` | Không tìm thấy Context Payload | `src/main/java/com/example/smartrec/service/impl/ContextPayloadServiceImpl.java` |
| `DATA_TRANSCRIPT_NOT_FOUND` | `NOT_FOUND` | Job chưa có transcript | `src/main/java/com/example/smartrec/service/impl/ContextPayloadServiceImpl.java` |
| `DATA_TRANSCRIPT_NOT_FOUND` | `NOT_FOUND` | Không tìm thấy transcript của cuộc họp | `src/main/java/com/example/smartrec/service/impl/ContextPayloadServiceImpl.java` |
| `DATA_TRANSCRIPT_NOT_FOUND` | `NOT_FOUND` | Transcript không chứa nội dung lời thoại hợp lệ | `src/main/java/com/example/smartrec/service/impl/ContextPayloadServiceImpl.java` |
| `EMAIL_ALREADY_EXISTS` | `CONFLICT` | Email đã tồn tại | `src/main/java/com/example/smartrec/service/impl/AuthServiceImpl.java` |
| `EMAIL_ALREADY_EXISTS` | `CONFLICT` | Email đã tồn tại trên tài khoản khác | `src/main/java/com/example/smartrec/service/impl/UserServiceImpl.java` |
| `EMPTY_DOWNLOAD_SELECTION` | `BAD_REQUEST` | Vui lòng chọn ít nhất một file để tải xuống | `src/main/java/com/example/smartrec/service/impl/MeetingServiceImpl.java` |
| `EMPTY_MEETING_SELECTION` | `BAD_REQUEST` | Vui lòng chọn ít nhất một tệp | `src/main/java/com/example/smartrec/service/impl/FolderServiceImpl.java` |
| `ERR_AI_WORKER_UNAVAILABLE` | `BAD_GATEWAY` | Không thể kết nối hoặc nhận kết quả từ AI Worker | `src/main/java/com/example/smartrec/service/impl/AiSttServiceImpl.java` |
| `ERR_CHUNK_TOO_LARGE` | `PAYLOAD_TOO_LARGE` | Chunk vượt quá kích thước cho phép  | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `ERR_EMPTY_KEYFRAME` | `BAD_REQUEST` | File ảnh Keyframe không được để trống | `src/main/java/com/example/smartrec/service/impl/SlideKeyframeStorageServiceImpl.java` |
| `ERR_EMPTY_TRANSCRIPT` | `BAD_REQUEST` | Kết quả STT phải có ít nhất một đoạn transcript | `src/main/java/com/example/smartrec/service/impl/SttServiceImpl.java` |
| `ERR_EMPTY_TRANSCRIPT` | `BAD_REQUEST` | Nội dung transcript không được để trống | `src/main/java/com/example/smartrec/service/impl/SttServiceImpl.java` |
| `ERR_FILE_EMPTY` | `BAD_REQUEST` | File không được để trống  | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java` |
| `ERR_FILE_READ_FAILED` | `INTERNAL_SERVER_ERROR` | Không thể đọc nội dung file WAV | `src/main/java/com/example/smartrec/service/impl/AiSttServiceImpl.java` |
| `ERR_FILE_TOO_LARGE` | `BAD_REQUEST` | Thời lượng media vượt quá giới hạn 4h | `src/main/java/com/example/smartrec/service/impl/DurationValidationServiceImpl.java` |
| `ERR_FILE_TOO_LARGE` | `PAYLOAD_TOO_LARGE` | File không vượt quá 2GB | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java` |
| `ERR_INVALID_FILE_CONTENT` | `BAD_REQUEST` | Không thể xác minh định dạng tệp | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `ERR_INVALID_FILE_CONTENT` | `BAD_REQUEST` | Không thể xác minh định dạng tệp đã tải lên | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java` |
| `ERR_INVALID_FILE_CONTENT` | `UNSUPPORTED_MEDIA_TYPE` | Nội dung tệp không khớp với định dạng được hỗ trợ | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `ERR_INVALID_FILE_CONTENT` | `UNSUPPORTED_MEDIA_TYPE` | Nội dung tệp không khớp với phần mở rộng được hỗ trợ | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java` |
| `ERR_INVALID_FILE_SIZE` | `BAD_REQUEST` | File size phải lớn hơn 0 | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `ERR_INVALID_FILE_TYPE` | `BAD_REQUEST` | Chỉ hỗ trợ file .mp4, .mkv, .mp3, .m4a | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `ERR_INVALID_FILE_TYPE` | `BAD_REQUEST` | Chỉ hổ trợ file WAV | `src/main/java/com/example/smartrec/service/impl/AiSttServiceImpl.java` |
| `ERR_INVALID_FILE_TYPE` | `BAD_REQUEST` | Chỉ hỗ trợ tệp .mp4, .mkv, .mp3, .m4a | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java` |
| `ERR_INVALID_FILE_TYPE` | `UNSUPPORTED_MEDIA_TYPE` | MIME type không khớp với định dạng tệp được hỗ trợ | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `ERR_INVALID_FILENAME` | `BAD_REQUEST` | Tên file không được để trống | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `ERR_INVALID_FILENAME` | `BAD_REQUEST` | Tên file không hợp lệ | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java` |
| `ERR_INVALID_KEYFRAME_TYPE` | `BAD_REQUEST` | Chỉ hỗ trợ ảnh PNG, JPEG và WebP | `src/main/java/com/example/smartrec/service/impl/SlideKeyframeStorageServiceImpl.java` |
| `ERR_INVALID_MEETING_ID` | `BAD_REQUEST` | Meeting ID không được để trống | `src/main/java/com/example/smartrec/service/impl/SlideKeyframeStorageServiceImpl.java` |
| `ERR_INVALID_MEETING_ID` | `BAD_REQUEST` | Meeting ID không hợp lệ | `src/main/java/com/example/smartrec/service/impl/SlideKeyframeStorageServiceImpl.java` |
| `ERR_INVALID_SPEAKER` | `BAD_REQUEST` | speakerId không được để trống | `src/main/java/com/example/smartrec/service/impl/SttServiceImpl.java` |
| `ERR_INVALID_SPEAKER` | `BAD_REQUEST` | Thiếu speakerId hoặc speakerLabel | `src/main/java/com/example/smartrec/service/impl/SttServiceImpl.java` |
| `ERR_INVALID_STT_REQUEST` | `BAD_REQUEST` | meetingId và processingJobId không được để trống | `src/main/java/com/example/smartrec/service/impl/SttServiceImpl.java` |
| `ERR_INVALID_STT_RESULT` | `BAD_REQUEST` |  success không được để trống | `src/main/java/com/example/smartrec/service/impl/SttServiceImpl.java` |
| `ERR_INVALID_STT_RESULT` | `BAD_REQUEST` | meetingId và processingJobId không được để trống | `src/main/java/com/example/smartrec/service/impl/SttServiceImpl.java` |
| `ERR_INVALID_TIMES` | `BAD_REQUEST` | Khoảng thời gian không hợp lệ | `src/main/java/com/example/smartrec/service/impl/MeetingSlideServiceImpl.java` |
| `ERR_INVALID_TIMESTAMP` | `BAD_REQUEST` | Timestamp phải lớn hơn hoặc bằng 0 | `src/main/java/com/example/smartrec/service/impl/SlideKeyframeStorageServiceImpl.java` |
| `ERR_INVALID_TOTAL_CHUNKS` | `BAD_REQUEST` | Total chunks phải lớn hơn 0 | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `ERR_INVALID_TRANSCRIPT_TIME` | `BAD_REQUEST` | Thời gian transcript không hợp lệ | `src/main/java/com/example/smartrec/service/impl/SttServiceImpl.java` |
| `ERR_JOB_NOT_FOUND` | `NOT_FOUND` | Không tìm thấy processing job | `src/main/java/com/example/smartrec/service/impl/SttServiceImpl.java` |
| `ERR_KEYFRAME_STORAGE_FAILED` | `SERVICE_UNAVAILABLE` | Không thể lưu ảnh Keyframe vào MinIO | `src/main/java/com/example/smartrec/service/impl/SlideKeyframeStorageServiceImpl.java` |
| `ERR_MEDIA_METADATA_READ_FAILED` | `BAD_REQUEST` | Duration của media không hợp lệ | `src/main/java/com/example/smartrec/service/impl/FfprobeServiceImpl.java` |
| `ERR_MEDIA_METADATA_READ_FAILED` | `BAD_REQUEST` | Không thể đọc duration của media | `src/main/java/com/example/smartrec/service/impl/FfprobeServiceImpl.java` |
| `ERR_MEDIA_METADATA_READ_FAILED` | `BAD_REQUEST` | Không thể đọc metadata của media | `src/main/java/com/example/smartrec/service/impl/FfprobeServiceImpl.java` |
| `ERR_MINIO_MOVE_MERGED_FILE` | `INTERNAL_SERVER_ERROR` | Không thể chuyển file đã merge vào thư mục người dùng | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `ERR_MINIO_STAT_FINAL_OBJECT` | `INTERNAL_SERVER_ERROR` | Không thể kiểm tra file đã merge trên MinIO | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `ERR_MINIO_UNAVAILABLE` | `INTERNAL_SERVER_ERROR` | Không thể lưu chunk vào MinIO | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `ERR_MINIO_UNAVAILABLE` | `SERVICE_UNAVAILABLE` | Không thể đọc file từ MinIO | `src/main/java/com/example/smartrec/service/impl/MinioServiceImpl.java` |
| `ERR_MINIO_UNAVAILABLE` | `SERVICE_UNAVAILABLE` | Không thể kết nối hoặc upload file lên MinIO | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java` |
| `ERR_MINIO_UNAVAILABLE` | `SERVICE_UNAVAILABLE` | Không thể tạo URL upload lên MinIO | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java` |
| `ERR_PENDING_UPLOAD_CLEANUP` | `SERVICE_UNAVAILABLE` | Không thể xóa tệp đang chờ lưu. Vui lòng thử lại. | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java` |
| `ERR_PENDING_UPLOAD_CONFIRM` | `SERVICE_UNAVAILABLE` | Không thể chuyển tệp sang danh sách cuộc họp | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java` |
| `ERR_STT_ENGINE_UNAVAILABLE` | `BAD_GATEWAY` | Không thể gửi yêu cầu STT đến AI  | `src/main/java/com/example/smartrec/service/impl/SttServiceImpl.java` |
| `ERR_STT_INVALID_RESPONSE` | `BAD_GATEWAY` | AI Worker không trả về kết quả STT hợp lệ | `src/main/java/com/example/smartrec/service/impl/AiSttServiceImpl.java` |
| `ERR_STT_INVALID_RESPONSE` | `BAD_GATEWAY` | AI Worker không trả về trường text hợp lệ | `src/main/java/com/example/smartrec/service/impl/AiSttServiceImpl.java` |
| `ERR_STT_JOB_MEETING_MISMATCH` | `CONFLICT` | Job không thuộc cuộc họp được yêu cầu | `src/main/java/com/example/smartrec/service/impl/SttServiceImpl.java` |
| `EXECUTION_ID_REQUIRED` | `BAD_REQUEST` | Worker executionId không được để trống | `src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java` |
| `FILE_ALREADY_EXISTS` | `CONFLICT` | File đã có trong hệ thống:  | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java` |
| `FOLDER_NAME_EXISTS` | `CONFLICT` | Bạn đã có thư mục trùng tên | `src/main/java/com/example/smartrec/service/impl/FolderServiceImpl.java` |
| `FOLDER_NAME_TOO_LONG` | `BAD_REQUEST` | Tên thư mục tối đa 100 ký tự | `src/main/java/com/example/smartrec/service/impl/FolderServiceImpl.java` |
| `FOLDER_NOT_FOUND` | `NOT_FOUND` | Không tìm thấy thư mục | `src/main/java/com/example/smartrec/service/impl/FolderServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/MeetingServiceImpl.java` |
| `FOLDER_NOT_FOUND` | `NOT_FOUND` | Không tìm thấy thư mục đích | `src/main/java/com/example/smartrec/service/impl/FolderServiceImpl.java` |
| `GOOGLE_ACCOUNT_LINK_REQUIRED` | `CONFLICT` | Email đã có tài khoản SmartRec. Đăng nhập tài khoản đó để liên kết Google. | `src/main/java/com/example/smartrec/service/impl/AuthServiceImpl.java` |
| `GOOGLE_EMAIL_IMMUTABLE` | `BAD_REQUEST` | Tài khoản đăng nhập bằng Google không thể thay đổi email. | `src/main/java/com/example/smartrec/service/impl/UserServiceImpl.java` |
| `INVALID_AI_RESULT_CALLBACK` | `BAD_REQUEST` | AI Result khong khop Job, Meeting hoac Stage | `src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java` |
| `INVALID_ATTRIBUTION_STATUS` | `BAD_REQUEST` | Trạng thái gán speaker không hợp lệ | `src/main/java/com/example/smartrec/service/impl/SttServiceImpl.java` |
| `INVALID_CALLBACK` | `BAD_REQUEST` | Stage không được để trống | `src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java` |
| `INVALID_CALLBACK_STATUS` | `BAD_REQUEST` | Callback status không hợp lệ cho Worker | `src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java` |
| `INVALID_CHUNK_FILE` | `BAD_REQUEST` | Chunk file không đc để trống  | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `INVALID_CHUNK_INDEX` | `BAD_REQUEST` | Chunk index không đc để trống  | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `INVALID_CHUNK_INDEX` | `BAD_REQUEST` | Chunk index nằm ngoài phạm vi cho phép | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `INVALID_CHUNKSUM` | `BAD_REQUEST` | Checksum MD5 không được để trống | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `INVALID_CONFIDENCE_SCORE` | `BAD_REQUEST` | Confidence score phải nằm trong khoảng từ 0 đến 1 | `src/main/java/com/example/smartrec/service/impl/TranscriptServiceImpl.java` |
| `INVALID_CURRENT_PASSWORD` | `BAD_REQUEST` | Mật khẩu hiện tại không chính xác | `src/main/java/com/example/smartrec/service/impl/UserServiceImpl.java` |
| `INVALID_EMAIL` | `BAD_REQUEST` | Email không hợp lệ | `src/main/java/com/example/smartrec/service/impl/UserServiceImpl.java` |
| `INVALID_EXPORT_FORMAT` | `BAD_REQUEST` | format phải là pdf hoặc csv | `src/main/java/com/example/smartrec/service/impl/MeetingReportExportServiceImpl.java` |
| `INVALID_FILENAME` | `BAD_REQUEST` | Tên file không được để trống | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `INVALID_FILENAME` | `BAD_REQUEST` | Tên file không hợp lệ | `src/main/java/com/example/smartrec/service/impl/MeetingServiceImpl.java` |
| `INVALID_FOLDER_ID` | `BAD_REQUEST` | Mã thư mục không hợp lệ | `src/main/java/com/example/smartrec/service/impl/FolderServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/MeetingServiceImpl.java` |
| `INVALID_FOLDER_NAME` | `BAD_REQUEST` | Tên thư mục không được để trống | `src/main/java/com/example/smartrec/service/impl/FolderServiceImpl.java` |
| `INVALID_FULL_NAME` | `BAD_REQUEST` | Họ và tên không được để trống | `src/main/java/com/example/smartrec/service/impl/UserServiceImpl.java` |
| `INVALID_FULL_NAME` | `BAD_REQUEST` | Họ và tên không hợp lệ | `src/main/java/com/example/smartrec/service/impl/UserServiceImpl.java` |
| `INVALID_GOOGLE_ID_TOKEN` | `UNAUTHORIZED` | gg id token không hợp lệ | `src/main/java/com/example/smartrec/service/impl/GoogleTokenServiceImpl.java` |
| `INVALID_GOOGLE_PROFILE` | `UNAUTHORIZED` | Tài khoản Google không có email đã xác minh hợp lệ | `src/main/java/com/example/smartrec/service/impl/AuthServiceImpl.java` |
| `INVALID_INTERNAL_TOKEN` | `UNAUTHORIZED` | Internal authentication failed | `src/main/java/com/example/smartrec/controller/AIInferenceController.java` |
| `INVALID_JOB_ID` | `BAD_REQUEST` | jobId không được để trống | `src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java` |
| `INVALID_JOB_STATUS` | `BAD_REQUEST` | Chỉ Job FAILED, DLQ hoặc CANCELLED mới được retry thủ công | `src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java` |
| `INVALID_JOB_STATUS` | `CONFLICT` | Chỉ Job PAUSED mới được tiếp tục | `src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java` |
| `INVALID_JOB_STATUS` | `CONFLICT` | Job không thể hủy ở trạng thái hiện tại | `src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java` |
| `INVALID_JOB_STATUS` | `CONFLICT` | Job không thể tạm dừng ở trạng thái hiện tại | `src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java` |
| `INVALID_MEETING_ID` | `BAD_REQUEST` | Mã tệp không hợp lệ | `src/main/java/com/example/smartrec/service/impl/FolderServiceImpl.java` |
| `INVALID_MEETING_STATUS` | `BAD_REQUEST` | status phải là UNPROCESSED, PENDING, PROCESSING, COMPLETED hoặc FAILED | `src/main/java/com/example/smartrec/service/impl/MeetingServiceImpl.java` |
| `INVALID_OBJECT_KEY` | `BAD_REQUEST` | Mã tệp tải lên không hợp lệ | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java` |
| `INVALID_OBJECT_KEY` | `FORBIDDEN` | Object key không thuộc người dùng hiện tại | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java` |
| `INVALID_OBJECT_KEY` | `FORBIDDEN` | Tệp tải lên không thuộc người dùng hiện tại | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java` |
| `INVALID_PAGINATION` | `BAD_REQUEST` | page must be non-negative and size must be between 1 and 50 | `src/main/java/com/example/smartrec/service/impl/WorkspaceSearchServiceImpl.java` |
| `INVALID_PAGINATION` | `BAD_REQUEST` | page phải lớn hơn hoặc bằng 0 và size phải trong khoảng 1-100 | `src/main/java/com/example/smartrec/service/impl/MeetingServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/TrashServiceImpl.java` |
| `INVALID_PHONE` | `BAD_REQUEST` | Số điện thoại không hợp lệ | `src/main/java/com/example/smartrec/service/impl/UserServiceImpl.java` |
| `INVALID_PROGRESS_REQUEST` | `BAD_REQUEST` | meetingId và jobId là bắt buộc | `src/main/java/com/example/smartrec/controller/WebSocketProgress.java` |
| `INVALID_REFRESH_TOKEN` | `UNAUTHORIZED` | Refresh Token không hợp lệ | `src/main/java/com/example/smartrec/service/impl/AuthServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/RefreshTokenServiceImpl.java` |
| `INVALID_REFRESH_TOKEN` | `UNAUTHORIZED` | Refresh token không thuộc phiên đăng nhập hiện tại. | `src/main/java/com/example/smartrec/service/impl/UserServiceImpl.java` |
| `INVALID_REQUEST` | `BAD_REQUEST` | Chunk upload request không được null | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `INVALID_REQUEST` | `BAD_REQUEST` | File WAV không được để trống | `src/main/java/com/example/smartrec/service/impl/AiSttServiceImpl.java` |
| `INVALID_REQUEST` | `BAD_REQUEST` | mediaFileId không được để trống | `src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java` |
| `INVALID_REQUEST` | `BAD_REQUEST` | merge request không được để null | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `INVALID_REQUEST` | `BAD_REQUEST` | Upload request không được null | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `INVALID_REQUEST` | `BAD_REQUEST` | upload session id không được để null | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `INVALID_SEARCH_QUERY` | `BAD_REQUEST` | q must not be blank | `src/main/java/com/example/smartrec/service/impl/WorkspaceSearchServiceImpl.java` |
| `INVALID_SLIDE_OBJECT_KEY` | `BAD_REQUEST` | Object key OCR không hợp lệ cho Job | `src/main/java/com/example/smartrec/service/impl/MeetingSlideServiceImpl.java` |
| `INVALID_SORT` | `BAD_REQUEST` | Trường sort không được hỗ trợ | `src/main/java/com/example/smartrec/service/impl/MeetingServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/TrashServiceImpl.java` |
| `INVALID_SPEAKER_ID` | `BAD_REQUEST` | speakerId does not belong to this meeting | `src/main/java/com/example/smartrec/service/impl/WorkspaceSearchServiceImpl.java` |
| `INVALID_STAGE` | `BAD_REQUEST` | Callback không đúng stage hiện tại của Job | `src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java` |
| `INVALID_TIME` | `BAD_REQUEST` | Timestamp không hợp lệ | `src/main/java/com/example/smartrec/service/impl/MeetingSlideServiceImpl.java` |
| `INVALID_TOTAL_CHUNKS` | `BAD_REQUEST` | total chunk không hợp lệ  | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `INVALID_TRANSCRIPT_ITEM` | `BAD_REQUEST` | Transcript item không được null | `src/main/java/com/example/smartrec/service/impl/TranscriptServiceImpl.java` |
| `INVALID_TRANSCRIPT_LIST` | `BAD_REQUEST` | Danh sách Transcript không được null | `src/main/java/com/example/smartrec/service/impl/TranscriptServiceImpl.java` |
| `INVALID_TRANSCRIPT_REQUEST` | `BAD_REQUEST` | Meeting ID và Processing Job ID không được để trống | `src/main/java/com/example/smartrec/service/impl/TranscriptServiceImpl.java` |
| `INVALID_TRANSCRIPT_REQUEST` | `BAD_REQUEST` | Transcript request không được để trống | `src/main/java/com/example/smartrec/service/impl/TranscriptServiceImpl.java` |
| `INVALID_TRANSCRIPT_TIMESTAMP` | `BAD_REQUEST` | Timestamp không hợp lệ | `src/main/java/com/example/smartrec/service/impl/TranscriptServiceImpl.java` |
| `INVALID_UPLOAD_SESSION_ID` | `BAD_REQUEST` | Upload session ID không được để trống | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `INVALID_UPLOAD_SESSION_ID` | `BAD_REQUEST` | Upload session ID không hợp lệ | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `INVALID_UPLOAD_SESSION_STATUS` | `CONFLICT` | Upload session không ở trạng thái cho phép merge | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `INVALID_UPLOAD_SESSION_STATUS` | `CONFLICT` | Upload session không ở trạng thái cho phép upload chunk | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `JOB_ID_REQUIRED` | `BAD_REQUEST` | Job ID không được để trống | `src/main/java/com/example/smartrec/service/impl/TranscriptServiceImpl.java` |
| `JOB_MEETING_MISMATCH` | `BAD_REQUEST` | Processing Job không thuộc Meeting được yêu cầu | `src/main/java/com/example/smartrec/service/impl/TranscriptServiceImpl.java` |
| `JOB_NOT_FOUND` | `NOT_FOUND` | job không tìm thấy | `src/main/java/com/example/smartrec/service/impl/JobProgressServiceImpl.java` |
| `JOB_NOT_FOUND` | `NOT_FOUND` | Không tìm thấy Job | `src/main/java/com/example/smartrec/service/impl/JobProgressAccessServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/MeetingSlideServiceImpl.java` |
| `JOB_NOT_FOUND` | `NOT_FOUND` | Không tìm thấy Job:  | `src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java` |
| `JOB_NOT_FOUND` | `NOT_FOUND` | Không tìm thấy Processing Job | `src/main/java/com/example/smartrec/service/impl/AIResultServiceImpl.java` |
| `JOB_NOT_FOUND` | `NOT_FOUND` | Processing Job không tồn tại | `src/main/java/com/example/smartrec/service/impl/TranscriptServiceImpl.java` |
| `JOB_STAGE_NOT_FOUND` | `NOT_FOUND` | Không tìm thấy Job Stage | `src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java` |
| `LLM_DISABLED` | `CONFLICT` | LLM enrichment is disabled for this deployment | `src/main/java/com/example/smartrec/controller/AIInferenceController.java` |
| `MD5_ERROR` | `INTERNAL_SERVER_ERROR` | không thể tính MD5 | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `MEDIA_ALREADY_TRASHED` | `CONFLICT` | File đã nằm trong thùng rác | `src/main/java/com/example/smartrec/service/impl/MeetingServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/TrashServiceImpl.java` |
| `MEDIA_NOT_FOUND` | `NOT_FOUND` | Không tìm thấy file hoặc bạn không có quyền truy cập | `src/main/java/com/example/smartrec/service/impl/TrashServiceImpl.java` |
| `MEDIA_NOT_IN_TRASH` | `CONFLICT` | Chỉ có thể xóa vĩnh viễn file đang ở thùng rác | `src/main/java/com/example/smartrec/service/impl/TrashServiceImpl.java` |
| `MEDIA_NOT_IN_TRASH` | `CONFLICT` | File không nằm trong thùng rác | `src/main/java/com/example/smartrec/service/impl/TrashServiceImpl.java` |
| `MEETING_ACCESS_DENIED` | `FORBIDDEN` | Bạn không có quyền truy cập cuộc họp này | `src/main/java/com/example/smartrec/service/AIUsageAnalyticsService.java<br>src/main/java/com/example/smartrec/service/impl/JobProgressAccessServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/MeetingAuditLogServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/MeetingProcessingServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/MeetingServiceImpl.java` |
| `MEETING_ACCESS_DENIED` | `FORBIDDEN` | Meeting management access denied | `src/main/java/com/example/smartrec/service/impl/PublicShareLinkServiceImpl.java` |
| `MEETING_ID_REQUIRED` | `BAD_REQUEST` | Meeting ID không được để trống | `src/main/java/com/example/smartrec/service/impl/TranscriptServiceImpl.java` |
| `MEETING_JOB_NOT_FOUND` | `NOT_FOUND` | Không tìm thấy Job thuộc cuộc họp | `src/main/java/com/example/smartrec/controller/MeetingResultsController.java<br>src/main/java/com/example/smartrec/service/impl/ReviewSavePreviewServiceImpl.java` |
| `MEETING_MEDIA_NOT_READY` | `CONFLICT` | File cuộc họp chưa sẵn sàng để xử lý | `src/main/java/com/example/smartrec/service/impl/MeetingProcessingServiceImpl.java` |
| `MEETING_NOT_FOUND` | `NOT_FOUND` | Không tìm thấy cuộc họp | `src/main/java/com/example/smartrec/service/impl/SttServiceImpl.java` |
| `MEETING_NOT_FOUND` | `NOT_FOUND` | Không tìm thấy cuộc họp liên kết với mediaFileId:  | `src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java` |
| `MEETING_NOT_FOUND` | `NOT_FOUND` | Không tìm thấy Meeting | `src/main/java/com/example/smartrec/service/impl/MeetingSlideServiceImpl.java` |
| `MEETING_NOT_FOUND` | `NOT_FOUND` | Meeting không tồn tại | `src/main/java/com/example/smartrec/service/impl/TranscriptServiceImpl.java` |
| `MEETING_NOT_FOUND` | `NOT_FOUND` | Một hoặc nhiều tệp không tồn tại | `src/main/java/com/example/smartrec/service/impl/FolderServiceImpl.java` |
| `MEETING_NOT_UNPROCESSED` | `CONFLICT` | Cuộc họp không ở trạng thái chờ xử lý AI | `src/main/java/com/example/smartrec/service/impl/MeetingProcessingServiceImpl.java` |
| `MEETING_RESULT_SCOPE_MISMATCH` | `CONFLICT` | Dữ liệu kết quả không thuộc Meeting/Job được yêu cầu | `src/main/java/com/example/smartrec/controller/MeetingResultsController.java<br>src/main/java/com/example/smartrec/service/impl/MeetingAuditLogServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/ReviewSavePreviewServiceImpl.java` |
| `MEETING_REVIEW_ASSIGNEE_LINKED` | `CONFLICT` | Không thể đổi tên người phụ trách đã liên kết với Speaker hoặc User | `src/main/java/com/example/smartrec/service/impl/MeetingReviewServiceImpl.java` |
| `MEETING_REVIEW_JOB_NOT_READY` | `CONFLICT` | Chỉ có thể lưu review cho Job hiện hành đã hoàn thành | `src/main/java/com/example/smartrec/service/impl/MeetingReviewServiceImpl.java` |
| `MERGED_OBJECT_CLEANUP_FAILED` | `SERVICE_UNAVAILABLE` | Không thể hủy file đã merge. Vui lòng thử lại. | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `MERGED_OBJECT_NOT_FOUND` | `CONFLICT` | Không tìm thấy file đã merge trên MinIO | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `MINIO_CHECK_FAILED` | `SERVICE_UNAVAILABLE` | Không thể kiểm tra object trên MinIO | `src/main/java/com/example/smartrec/service/impl/MinioServiceImpl.java` |
| `MINIO_GET_OBJECT_FAILED` | `SERVICE_UNAVAILABLE` | Không thể lấy object từ MinIO | `src/main/java/com/example/smartrec/service/impl/MinioServiceImpl.java` |
| `MINIO_UNAVAILABLE` | `SERVICE_UNAVAILABLE` | Không thể kết nối hoặc kiểm tra object trên MinIO | `src/main/java/com/example/smartrec/service/impl/MinioServiceImpl.java` |
| `MINIO_UNAVAILABLE` | `SERVICE_UNAVAILABLE` | Không thể kiểm tra Bucket trên MinIO | `src/main/java/com/example/smartrec/service/impl/MinioServiceImpl.java` |
| `MINIO_UNAVAILABLE` | `SERVICE_UNAVAILABLE` | Không thể tạo URL truy cập ảnh slide trên MinIO | `src/main/java/com/example/smartrec/service/impl/MinioServiceImpl.java` |
| `MINIO_UPLOAD_FAILED` | `SERVICE_UNAVAILABLE` | Không thể upload file lên MinIO | `src/main/java/com/example/smartrec/service/impl/MinioServiceImpl.java` |
| `NO_RETRYABLE_STAGE` | `CONFLICT` | Job không còn stage nào cần xử lý lại | `src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java` |
| `OBJECT_NOT_FOUND` | `BAD_REQUEST` | Không thể kiểm tra tệp tải lên đang chờ lưu | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java` |
| `OBJECT_NOT_FOUND` | `BAD_REQUEST` | Không tìm thấy tệp tải lên đang chờ lưu | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java` |
| `OBJECT_NOT_FOUND` | `NOT_FOUND` | Object không tồn tại:  | `src/main/java/com/example/smartrec/service/impl/MinioServiceImpl.java` |
| `OBJECT_SIZE_MISMATCH` | `BAD_REQUEST` | Kích thước tệp không khớp metadata upload | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java` |
| `OBJECT_SIZE_MISMATCH` | `BAD_REQUEST` | Kích thước tệp sau khi xác nhận không khớp | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java` |
| `OCR_EXECUTION_LEASE_LOST` | `CONFLICT` | Job không còn nhận metadata OCR | `src/main/java/com/example/smartrec/service/impl/MeetingSlideServiceImpl.java` |
| `PASSWORD_NOT_SET` | `BAD_REQUEST` | Tài khoản chưa thiết lập mật khẩu | `src/main/java/com/example/smartrec/service/impl/UserServiceImpl.java` |
| `PAUSE_NOT_REQUESTED` | `CONFLICT` | Job chưa có yêu cầu tạm dừng | `src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java` |
| `PENDING_UPLOAD_ALREADY_CONFIRMED` | `CONFLICT` | Tệp này đã được xác nhận lưu | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java` |
| `PENDING_UPLOAD_METADATA_MISMATCH` | `BAD_REQUEST` | Thông tin tệp không khớp với upload tạm đã được cấp | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java` |
| `PENDING_UPLOAD_NOT_ACTIVE` | `CONFLICT` | Tệp tải lên đã bị hủy hoặc hết hạn | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java` |
| `PENDING_UPLOAD_NOT_FOUND` | `NOT_FOUND` | Không tìm thấy tệp đang chờ lưu | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java` |
| `PENDING_UPLOAD_NOT_FOUND` | `NOT_FOUND` | Không tìm thấy tệp tải lên đang chờ lưu | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java` |
| `PHONE_ALREADY_EXISTS` | `CONFLICT` | Số điện thoại đã tồn tại | `src/main/java/com/example/smartrec/service/impl/AuthServiceImpl.java` |
| `PHONE_ALREADY_EXISTS` | `CONFLICT` | Số điện thoại đã tồn tại trên tài khoản khác | `src/main/java/com/example/smartrec/service/impl/UserServiceImpl.java` |
| `REDIS_ERROR` | `INTERNAL_SERVER_ERROR` | Không thể cập nhật trạng thái của chunk | `src/main/java/com/example/smartrec/service/impl/UploadSessionRedisServiceImpl.java` |
| `REDIS_ERROR` | `INTERNAL_SERVER_ERROR` | Không thể đếm trạng thái chunk | `src/main/java/com/example/smartrec/service/impl/UploadSessionRedisServiceImpl.java` |
| `REDIS_ERROR` | `INTERNAL_SERVER_ERROR` | Không thể kiểm tra danh sách chunk còn thiếu | `src/main/java/com/example/smartrec/service/impl/UploadSessionRedisServiceImpl.java` |
| `REDIS_ERROR` | `INTERNAL_SERVER_ERROR` | Không thể kiểm tra trạng thái của chunk | `src/main/java/com/example/smartrec/service/impl/UploadSessionRedisServiceImpl.java` |
| `REDIS_ERROR` | `INTERNAL_SERVER_ERROR` | Không thể lấy upload session từ Redis | `src/main/java/com/example/smartrec/service/impl/UploadSessionRedisServiceImpl.java` |
| `REDIS_ERROR` | `INTERNAL_SERVER_ERROR` | Không thể lưu upload session vào Redis | `src/main/java/com/example/smartrec/service/impl/UploadSessionRedisServiceImpl.java` |
| `REDIS_ERROR` | `INTERNAL_SERVER_ERROR` | Không thể xác minh nhóm chunk đã tải lên | `src/main/java/com/example/smartrec/service/impl/UploadSessionRedisServiceImpl.java` |
| `REDIS_ERROR` | `INTERNAL_SERVER_ERROR` | Không thể xóa upload session khỏi Redis | `src/main/java/com/example/smartrec/service/impl/UploadSessionRedisServiceImpl.java` |
| `REFRESH_TOKEN_EXPIRED` | `UNAUTHORIZED` | Refresh token đã hết hạn | `src/main/java/com/example/smartrec/service/impl/RefreshTokenServiceImpl.java` |
| `REFRESH_TOKEN_NOT_FOUND` | `NOT_FOUND` | Không tìm thấy Refresh token | `src/main/java/com/example/smartrec/service/impl/RefreshTokenServiceImpl.java` |
| `REFRESH_TOKEN_REVOKED` | `UNAUTHORIZED` | Refresh token đã bị thu hồi | `src/main/java/com/example/smartrec/service/impl/RefreshTokenServiceImpl.java` |
| `SAME_PASSWORD` | `BAD_REQUEST` | Mật khẩu mới không được trùng mật khẩu hiện tại | `src/main/java/com/example/smartrec/service/impl/UserServiceImpl.java` |
| `SHARE_LINK_REVOKED` | `CONFLICT` | Share link is revoked | `src/main/java/com/example/smartrec/service/impl/PublicShareLinkServiceImpl.java` |
| `SHARE_PASSCODE_RATE_LIMITED` | `TOO_MANY_REQUESTS` | Too many passcode attempts; try again later | `src/main/java/com/example/smartrec/service/impl/PublicShareLinkServiceImpl.java` |
| `SLIDE_ALREADY_EXISTS` | `CONFLICT` | Slide ID đã tồn tại với metadata định danh khác | `src/main/java/com/example/smartrec/service/impl/MeetingSlideServiceImpl.java` |
| `SLIDE_ID_REQUIRED` | `BAD_REQUEST` | Thiếu định danh slide/meeting/job | `src/main/java/com/example/smartrec/service/impl/MeetingSlideServiceImpl.java` |
| `SLIDE_JOB_MEETING_MISMATCH` | `CONFLICT` | Job không thuộc Meeting | `src/main/java/com/example/smartrec/service/impl/MeetingSlideServiceImpl.java` |
| `SPEAKER_ID_CONFLICT` | `CONFLICT` | UUID speaker đã thuộc mapping khác | `src/main/java/com/example/smartrec/service/impl/SttServiceImpl.java` |
| `SPEAKER_ID_MISMATCH` | `BAD_REQUEST` | speakerId không khớp với speakerLabel | `src/main/java/com/example/smartrec/service/impl/SttServiceImpl.java` |
| `SPEAKER_ID_REQUIRED` | `BAD_REQUEST` | Speaker ID không được để trống | `src/main/java/com/example/smartrec/service/impl/TranscriptServiceImpl.java` |
| `SPEAKER_ID_REQUIRED` | `BAD_REQUEST` | Thiếu speakerId | `src/main/java/com/example/smartrec/service/impl/MeetingSpeakerServiceImpl.java` |
| `SPEAKER_MAPPING_AMBIGUOUS` | `CONFLICT` | Có nhiều speaker trùng nhãn trong cuộc họp | `src/main/java/com/example/smartrec/service/impl/SttServiceImpl.java` |
| `SPEAKER_MEETING_MISMATCH` | `BAD_REQUEST` | Speaker không thuộc Meeting được yêu cầu | `src/main/java/com/example/smartrec/service/impl/TranscriptServiceImpl.java` |
| `SPEAKER_MEETING_MISMATCH` | `CONFLICT` | Speaker không thuộc cuộc họp này | `src/main/java/com/example/smartrec/service/impl/SttServiceImpl.java` |
| `SPEAKER_NOT_FOUND` | `BAD_REQUEST` | Một hoặc nhiều Speaker không tồn tại | `src/main/java/com/example/smartrec/service/impl/TranscriptServiceImpl.java` |
| `SPEAKER_NOT_FOUND` | `BAD_REQUEST` | speakerId chưa được đăng ký | `src/main/java/com/example/smartrec/service/impl/SttServiceImpl.java` |
| `SPEAKER_NOT_FOUND` | `NOT_FOUND` | Không tìm thấy người nói | `src/main/java/com/example/smartrec/service/impl/MeetingSpeakerServiceImpl.java` |
| `STALE_EXECUTION_CALLBACK` | `CONFLICT` | Callback không thuộc execution lease hiện tại của Job | `src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java` |
| `STALE_EXECUTION_CALLBACK` | `CONFLICT` | Callback thiếu execution ID hợp lệ hoặc không thuộc execution hiện tại của Job | `src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java` |
| `STALE_EXECUTION_CALLBACK` | `CONFLICT` | Execution lease không còn hợp lệ cho inference | `src/main/java/com/example/smartrec/service/impl/AIModelRouter.java` |
| `STALE_JOB_CALLBACK` | `CONFLICT` | Callback thuộc về Job không còn active của Meeting | `src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java` |
| `STT_EXECUTION_LEASE_LOST` | `CONFLICT` | Execution không sở hữu lease OUTPUT còn hiệu lực | `src/main/java/com/example/smartrec/service/impl/SttServiceImpl.java` |
| `STT_INACTIVE_JOB` | `CONFLICT` | Job không còn là Job đang hoạt động của cuộc họp | `src/main/java/com/example/smartrec/service/impl/SttServiceImpl.java` |
| `STT_JOB_NOT_RUNNING` | `CONFLICT` | Job không còn nhận kết quả STT | `src/main/java/com/example/smartrec/service/impl/SttServiceImpl.java` |
| `TERMINAL_JOB_CALLBACK` | `CONFLICT` | Không nhận callback cho Job đã kết thúc | `src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java` |
| `TRANSCRIPT_DATA_INCONSISTENT` | `CONFLICT` | Transcript speaker data is inconsistent | `src/main/java/com/example/smartrec/service/impl/WorkspaceSearchServiceImpl.java` |
| `TRANSCRIPT_NOT_READY` | `CONFLICT` | The active meeting transcript is not ready for search | `src/main/java/com/example/smartrec/service/impl/WorkspaceSearchServiceImpl.java` |
| `TRANSCRIPT_TEXT_REQUIRED` | `BAD_REQUEST` | Nội dung câu thoại không được để trống | `src/main/java/com/example/smartrec/service/impl/TranscriptServiceImpl.java` |
| `UNAUTHORIZED` | `UNAUTHORIZED` | Authentication required | `src/main/java/com/example/smartrec/service/impl/PublicShareLinkServiceImpl.java` |
| `UNAUTHORIZED` | `UNAUTHORIZED` | Yêu cầu đăng nhập | `src/main/java/com/example/smartrec/controller/WebSocketProgress.java<br>src/main/java/com/example/smartrec/service/AIUsageAnalyticsService.java<br>src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/FolderServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/JobProgressAccessServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/MeetingAuditLogServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/MeetingProcessingServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/MeetingServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/TrashServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/UserServiceImpl.java` |
| `UNSUPPORTED_AI_TASK_TYPE` | `BAD_REQUEST` | Loại tác vụ AI không được hỗ trợ | `src/main/java/com/example/smartrec/service/impl/AIResponseValidatorImpl.java` |
| `UNSUPPORTED_FINGERPRINT_VERSION` | `BAD_REQUEST` | Fingerprint version không được hỗ trợ | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `UPLOAD_ALREADY_SAVED` | `CONFLICT` | Tệp đã được lưu chính thức và không thể hủy upload | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `UPLOAD_SESSION_DB_SAVE_FAILED` | `INTERNAL_SERVER_ERROR` | Không thể lưu upload session vào PostgreSQL | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `UPLOAD_SESSION_NOT_FOUND` | `NOT_FOUND` | Không tìm thấy upload session | `src/main/java/com/example/smartrec/service/impl/UploadSessionRedisServiceImpl.java` |
| `UPLOAD_SESSION_NOT_FOUND` | `NOT_FOUND` | Không tìm thấy upload session trong PostgreSQL | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `UPLOAD_SESSION_NOT_OWNED` | `FORBIDDEN` | Upload session không thuộc người dùng hiện tại | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `UPLOAD_SESSION_REDIS_EXPIRED` | `CONFLICT` | Upload session trong Redis đã hết hạn. Không đủ thông tin fileName để retry merge. | `src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `USER_NOT_FOUND` | `NOT_FOUND` | Không tìm thấy người dùng | `src/main/java/com/example/smartrec/service/impl/UserServiceImpl.java` |
| `USER_NOT_FOUND` | `UNAUTHORIZED` | Không tìm thấy người dùng đăng nhập | `src/main/java/com/example/smartrec/service/impl/FileServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/FolderServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/JobProgressAccessServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/MeetingAuditLogServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/MeetingProcessingServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/MeetingServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/TrashServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/UploadServiceImpl.java` |
| `USER_NOT_FOUND` | `UNAUTHORIZED` | User not found | `src/main/java/com/example/smartrec/service/impl/PublicShareLinkServiceImpl.java` |
| `VALIDATION_ERROR` | `BAD_REQUEST` | Dữ liệu điền mẫu Word không hợp lệ | `src/main/java/com/example/smartrec/service/impl/WordExporterServiceImpl.java` |
| `VALIDATION_ERROR` | `BAD_REQUEST` | Dữ liệu không hợp lệ | `src/main/java/com/example/smartrec/service/impl/MeetingAuditLogServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/MeetingReviewServiceImpl.java<br>src/main/java/com/example/smartrec/service/impl/ReviewSavePreviewServiceImpl.java` |
| `WORD_EXPORT_FAILED` | `INTERNAL_SERVER_ERROR` | Không thể tạo tệp Word | `src/main/java/com/example/smartrec/service/impl/WordExporterServiceImpl.java` |
| `WORD_TEMPLATE_INVALID` | `INTERNAL_SERVER_ERROR` | Không thể đọc mẫu Word | `src/main/java/com/example/smartrec/service/impl/WordExporterServiceImpl.java` |
| `WORD_TEMPLATE_NOT_FOUND` | `INTERNAL_SERVER_ERROR` | Không tìm thấy mẫu Word | `src/main/java/com/example/smartrec/service/impl/WordExporterServiceImpl.java` |
| `WORD_TEMPLATE_PLACEHOLDER_MISSING` | `INTERNAL_SERVER_ERROR` | Mẫu Word thiếu trường bắt buộc | `src/main/java/com/example/smartrec/service/impl/WordExporterServiceImpl.java` |

## 7. Backend - AI Service Communication

1. `JobServiceImpl` ghi `Job`, stages và `JobDispatchOutbox` vào PostgreSQL trong transaction.
2. `JobDispatchOutboxDispatcher` chạy định kỳ, lấy record đến hạn rồi gọi `JobQueueServiceImpl`.
3. Backend POST tới AI Engine bằng HTTP với header `X-Internal-Token`. Nếu lỗi, dispatcher tăng `attemptCount`, ghi `lastError`, dời `availableAt` theo backoff và thử lại sau.
4. Worker gọi heartbeat và callback của Backend. Controller xác minh internal token và execution ID; Service cập nhật state machine/lease, stages, kết quả, retry và trạng thái meeting.
5. Progress event được gửi sau commit qua WebSocket/STOMP. Redis trong Backend không làm queue cho quy trình này.

| Thành phần | Implementation thực tế | Vị trí |
|---|---|---|
| Queue | Chưa có queue client phía Backend; dùng DB outbox + HTTP enqueue | `JobDispatchOutboxDispatcher`, `JobQueueServiceImpl` |
| Redis channel/key cho AI job | Not found in Backend source code | `RedisConfig`, `UploadSessionRedisServiceImpl` |
| Message format | Enqueue gửi HTTP POST không body riêng; callback dùng DTO | `WorkerCallbackRequest`, `SttResultRequest`, `InternalLLMContracts` |
| HTTP endpoint | `/internal/jobs/{jobId}/enqueue`; LLM prepare/generate/validate; STT request path cấu hình | `JobQueueServiceImpl`, `LocalLLMAdapterClient`, `SttServiceImpl` |
| Callback endpoint | `/jobs/{jobId}/callback`; `/internal/stt/callback`; `/internal/jobs/{jobId}/ai-result`; `/internal/ai-usage` | Controllers tương ứng |
| Retry mechanism | Outbox backoff tới 60 giây; job retry cấu hình tối đa 5 lần mặc định | `JobDispatchOutboxDispatcher`, `JobServiceImpl`, `application.yml` |
| DLQ | `JobStatus.DLQ` sau khi job retry hết; không thấy DLQ Redis riêng trong Java | `JobStatus`, `JobServiceImpl` |
| Job status/progress | `JobStatus`, `JobStageStatus`, `PipelineStage`, heartbeat/lease và STOMP progress | `enums/`, `Job.java`, `JobStage.java`, `WebSocketConfig.java` |
| Progress tracking | Backend phát `/topic/jobs/{jobId}` qua Spring simple broker | `JobProgressPublisherServiceImpl`, `WebSocketConfig` |

`docker-compose.yml` khai báo Redis làm Celery broker/result backend trong cấu hình AI Engine/worker, nhưng đó là cấu hình service ngoài phạm vi Java source; báo cáo không suy diễn payload hoặc retry behavior của Python worker.

## 8. Database & PostgreSQL Conventions

### 8.1. Cấu hình persistence

| Item | Cấu hình thực tế |
|---|---|
| Database/driver | PostgreSQL; `org.postgresql.Driver`; Compose dùng `postgres:15-alpine` |
| ORM | Spring Data JPA / Hibernate |
| Naming | Tên bảng phần lớn snake_case, cấu hình tên rõ bằng `@Table`; tên cột được gán qua `@Column` ở nhiều entity |
| Migration tool | Không thấy Flyway hoặc Liquibase |
| Schema management | `spring.jpa.hibernate.ddl-auto: update`; `spring.sql.init.mode: always`; `defer-datasource-initialization: true`; `src/main/resources/schema.sql` chạy SQL khởi tạo/điều chỉnh |
| SQL migrations | Thư mục `migrations/` có script thủ công đặt tên ngày + chức năng; không thấy migration runner trong Maven |
| Database version | PostgreSQL 15 trong Docker Compose; chưa xác minh server đang chạy thực tế |

### 8.2. Tables/entities được xác định từ source và migrations

Các cột dưới đây là những field tiêu biểu trong entity, không phải full DDL. Hầu hết quan hệ được biểu diễn bằng UUID ID field; không thấy JPA `@ManyToOne`/`@OneToMany`/`@JoinColumn` trong entity. Một số FK/index được định nghĩa riêng trong SQL migration.

| Table | Entity / nguồn | Cột tiêu biểu | Relationships / ghi chú |
|---|---|---|---|
| `action_items` | `ActionItem` | `meeting_id`, `processing_job_id`, `task_name`, assignee IDs, `source_refs` | ID tham chiếu meeting/job/user/speaker/transcript; migration bổ sung speaker identity |
| `ai_usage` | `AiUsage` | `job_id`, `meeting_id`, provider/task, token counts, duration, cost | IDs scalar |
| `context_payloads` | `ContextPayload` | `meeting_id`, `payload` (`jsonb`) | ID meeting scalar |
| `folders` | `Folder` | `user_id`, `parent_id`, `name`, `name_key` | Migration FK user; parent folder composite FK `(parent_id,user_id)` |
| `processing_jobs` | `Job` | `media_file_id`, `meeting_id`, status/stage, retry, execution/lease timestamps | IDs scalar; migration `job_dispatch_outbox.job_id` references this table |
| `job_stages` | `JobStage` | `job_id`, stage/status, retry, error, started/completed times | Unique index `(job_id, stage)` trong `schema.sql` |
| `job_dispatch_outbox` | `JobDispatchOutbox` | `job_id`, attempts, available/dispatched times, last error | FK tới `processing_jobs(id)`; index cho pending records |
| `media_file` | `MediaFile` | `workspace_id`, `uploaded_by`, object key, mime/size, status, deleted/purge timestamps | IDs scalar |
| `meetings` | `Meeting` | workspace/media/folder IDs, title, status, active job, deleted timestamp | `media_file_id` unique trong entity; folder FK/index được migration khai báo |
| `meeting_audit_logs` | `MeetingAuditLog` | meeting/job IDs, event/entity/field, old/new values | Migration bổ sung job ID/review values |
| `meeting_slides` | `MeetingSlide` | meeting/job IDs, timestamp, object key, OCR text/topic | IDs scalar |
| `ocr_results` | `OCRResult` | keyframe ID, extracted text | Keyframe ID scalar |
| `pending_media_uploads` | `PendingMediaUpload` | user ID, object key, filename/size/mime, title | Entity có index; SQL migration tạo bảng/index |
| `public_share_links` | `PublicShareLink` | meeting/creator IDs, token/passcode hashes, status/expiry | SQL FK tới meetings/users; index theo meeting/created |
| `refresh_tokens` | `RefreshToken` | user ID, token, expiry, revoked, created | User ID scalar |
| `share_link_audits` | `ShareLinkAudit` | share link/actor IDs, action, timestamp, metadata | SQL FK tới public share link/users |
| `slide_keyframes` | `SlideKeyframe` | meeting ID, timestamp, object key, content type/size/checksum | Meeting ID scalar |
| `speakers` | `Speaker` | meeting ID, AI label, real name | Migration khai báo unique key phục vụ action-item FK |
| `speaker_segments` | `SpeakerSegment` | meeting ID, speaker label, start/end | Meeting ID scalar |
| `meeting_summaries` | `Summary` | meeting/job IDs, executive summary, raw LLM response | IDs scalar |
| `transcripts` | `Transcript` | meeting/job/speaker IDs, attribution status, start/end ms | Migration cho phép `speaker_id` null và thêm attribution status; FTS index trong SQL migration |
| `upload_sessions` | `UploadSession` | user ID, chunk totals/count, status, timestamps | User ID scalar; session state cũng có Redis representation |
| `users` | `User` | email/phone, password hash, auth provider, provider ID | Gốc user IDs của một số bảng |
| `workspace_members` | `WorkspaceMember` | workspace/user IDs, role, joined time | IDs scalar |
| `prompt_registry` | Chỉ xuất hiện trong migration `20261124_meeting_audit_prompt_registry.sql` | Khai báo migration: prompt registry fields | Không tìm thấy Entity Java tương ứng |

### 8.3. Quy ước PostgreSQL quan sát được

- Primary key phổ biến là `UUID` với `@GeneratedValue(strategy = GenerationType.UUID)`.
- Enum status/stage thường ánh xạ `EnumType.STRING`; `schema.sql` đồng bộ check constraint cho job/stage status.
- Timestamp entity thường là `Instant`; có `@CreationTimestamp`/`@UpdateTimestamp`. SQL migration dùng `TIMESTAMP WITH TIME ZONE` cho các cột lease/outbox. `ErrorResponseDTO.timestamp` là `LocalDateTime`.
- JSONB được khai báo trực tiếp ở `ContextPayload.payload` (`columnDefinition="jsonb"`, Hibernate `@JdbcTypeCode(SqlTypes.JSON)`); một số entity khác có JSONB metadata.
- Soft delete có các cột `deleted_at`/`purge_at` và luồng trash; không thấy Hibernate `@SQLDelete` hoặc `@Where` ở entity.
- Index được tạo trong migration SQL và một số `@Table(indexes=...)`; ví dụ outbox pending, folder, share-link, transcript full-text.
- Entity dùng nhiều scalar UUID fields thay vì object associations JPA.

## 9. Code Formatting & Lint

| Rule | Convention quan sát được | Evidence |
|---|---|---|
| Indentation | Phần lớn code dùng indent 4 spaces; source có một số file/đoạn không đồng nhất | Java source, không có `.editorconfig` |
| Naming | Package lowercase; class PascalCase; method/field camelCase phổ biến. Một số tên hiện có không đồng nhất/typo, ví dụ `ContextPayloadControllerv`, `UserProfileReponse`, `JobProgressEventReponse` | Tên class và file trong `src/main/java` |
| Package organization | Layered theo package; implementation dưới `service/impl`; DTO dưới `model/dto`; không có mapper package | Cây source |
| Java style | Constructor injection phổ biến; Lombok annotations (`@RequiredArgsConstructor`, `@Getter`, `@Data`, `@Builder`) được dùng; nhiều style vẫn trộn giữa các class | Controllers/services/entities |
| Formatter | Not found | Không tìm thấy `.editorconfig` hoặc formatter config |
| Lint | Not found | Không thấy Checkstyle, Spotless, PMD, Sonar config/plugin trong repo/POM |
| Validation | Bean Validation qua `@Valid`, `@Validated`, Jakarta constraints; một số kiểm tra nghiệp vụ làm thủ công trong Service | DTOs và controllers; starter validation trong `pom.xml` |
| Logging | SLF4J qua Lombok `@Slf4j` hoặc `LoggerFactory`; có structured placeholders; handler log lỗi tổng quát | Service/controller/`GlobalExceptionHandler` |
| Encoding/compiler | Maven `project.build.sourceEncoding=UTF-8`; Java source/target 17 | `pom.xml` |

## 10. Git Workflow

| Item | Thông tin quan sát được |
|---|---|
| Current branch | `totalTokens` |
| Branch naming | Có nhiều dạng tên trong local/remotes: `feature/...`, `feat/...`, `fix/...`, `Test/...`, `Tester/...`, tên PascalCase và kebab-case. Không tìm thấy một quy tắc chuẩn được tài liệu hóa |
| Commit convention | History gần nhất có message mô tả bằng tiếng Việt, tiếng Anh và một số message ngắn như `data_doc`; không thấy quy ước bắt buộc/prefix thống nhất |
| Merge strategy | Not determined from repository |
| Code review | Not determined from repository; không suy ra từ branch/history |
| Worktree tại thời điểm scan | Git status cho thấy năm tài liệu `docs/database/Database_Audit_Report.md`, `Database_Data_Dictionary.csv`, `Database_Documentation.md`, `Database_ERD.md`, `Database_Schema.sql` đang modified trước khi tạo báo cáo này |
| Repository guidance | `README.md` hướng dẫn chạy và nhắc không commit `.env`, credentials, API tokens/model weights; không thấy `CONTRIBUTING` |

Recent commit history (5 commit gần nhất tại thời điểm scan) có ngày 2026-11-26/27, và subject mô tả trực tiếp các thay đổi. Đây chỉ là lịch sử quan sát được, không chứng minh quy trình merge hoặc review.

## 11. Backend Coding Conventions Summary

| Category | Convention hiện tại | Evidence |
|---|---|---|
| Package structure | Controller/service/repository/entity; service implementation dưới `service/impl`; DTO dưới `model/dto` | `src/main/java/com/example/smartrec/` |
| Controller naming | Hậu tố `Controller`; REST mapping qua Spring MVC annotations | `controller/*Controller.java` |
| Service naming | Service interface và implementation `*Service` / `*ServiceImpl` ở nhiều module; không áp dụng tuyệt đối | `service/`, `service/impl/` |
| DTO naming | Request/Response suffix thường dùng; có một số spelling không đồng nhất đang tồn tại | `model/dto/` |
| Repository naming | `*Repository`, phần lớn Spring Data JPA interfaces | `repository/` |
| Entity naming | JPA `@Entity`, explicit `@Table` phần lớn; columns snake_case | `entity/` |
| API response | Trả DTO/`ResponseEntity` trực tiếp; không có envelope thành công dùng chung; lỗi theo `ErrorResponseDTO` | Controllers và `exception/` |
| Exception handling | `@RestControllerAdvice`; custom `BusinessException` mang status/code/message/detail | `GlobalExceptionHandler`, `BusinessException` |
| Validation | `@Valid` + Jakarta constraints và kiểm tra trong Service | DTO/controller/service |
| Database naming | Table/column chủ yếu snake_case; UUID IDs; enum string; timestamp dùng `Instant` ở entities | Entities, migrations |
| Logging | SLF4J, thường qua `@Slf4j`, structured parameters; mixed usage | Service implementations |
| Security | JWT bearer, stateless HTTP; internal endpoints dùng shared token header; STOMP interceptor | `SecurityConfig`, `JwtAuthenticationFilter`, callbacks |
| Transaction | `@Transactional` theo method nghiệp vụ, gồm read-only reads | Service implementations |
| File storage | MinIO SDK; chunk upload; Redis session/chunk state, PostgreSQL metadata | `MinioServiceImpl`, `UploadServiceImpl`, Redis service |
| AI communication | HTTP RestTemplate + internal token; PostgreSQL outbox; worker callback/heartbeat | AI client, outbox dispatcher, controllers |
| Coding style | Java 17, Lombok, chưa thấy formatter/linter được cấu hình | `pom.xml`, source |

## 12. Evidence & Source File References

- Build/dependencies: [`pom.xml`](pom.xml)
- Runtime settings, datasource, Redis, MinIO, AI URLs, limits: [`src/main/resources/application.yml`](src/main/resources/application.yml)
- SQL startup schema: [`src/main/resources/schema.sql`](src/main/resources/schema.sql)
- Docker service image versions: [`docker-compose.yml`](docker-compose.yml)
- Security/JWT: [`config/SecurityConfig.java`](src/main/java/com/example/smartrec/config/SecurityConfig.java), [`security/JwtAuthenticationFilter.java`](src/main/java/com/example/smartrec/security/JwtAuthenticationFilter.java), [`security/JwtService.java`](src/main/java/com/example/smartrec/security/JwtService.java)
- Job API and pipeline: [`controller/JobController.java`](src/main/java/com/example/smartrec/controller/JobController.java), [`service/JobService.java`](src/main/java/com/example/smartrec/service/JobService.java), [`service/impl/JobServiceImpl.java`](src/main/java/com/example/smartrec/service/impl/JobServiceImpl.java), [`service/impl/JobDispatchOutboxDispatcher.java`](src/main/java/com/example/smartrec/service/impl/JobDispatchOutboxDispatcher.java)
- AI HTTP calls: [`service/impl/JobQueueServiceImpl.java`](src/main/java/com/example/smartrec/service/impl/JobQueueServiceImpl.java), [`service/LocalLLMAdapterClient.java`](src/main/java/com/example/smartrec/service/LocalLLMAdapterClient.java), [`service/impl/SttServiceImpl.java`](src/main/java/com/example/smartrec/service/impl/SttServiceImpl.java)
- DTO and exception: [`model/dto/WorkerCallbackRequest.java`](src/main/java/com/example/smartrec/model/dto/WorkerCallbackRequest.java), [`exception/GlobalExceptionHandler.java`](src/main/java/com/example/smartrec/exception/GlobalExceptionHandler.java), [`exception/ErrorResponseDTO.java`](src/main/java/com/example/smartrec/exception/ErrorResponseDTO.java), [`exception/BusinessException.java`](src/main/java/com/example/smartrec/exception/BusinessException.java)
- Persistence examples: [`entity/Job.java`](src/main/java/com/example/smartrec/entity/Job.java), [`entity/ContextPayload.java`](src/main/java/com/example/smartrec/entity/ContextPayload.java), [`entity/MediaFile.java`](src/main/java/com/example/smartrec/entity/MediaFile.java), [`repository/JobRepository.java`](src/main/java/com/example/smartrec/repository/JobRepository.java)
- SQL migrations: [`migrations/`](migrations/)
- Git/workflow evidence: `.git` metadata, [`README.md`](README.md), and current Git status/history.

## 13. Missing Information / Not Determined

- Không xác minh được PostgreSQL/Redis/MinIO server đang chạy thực tế; version nêu ở đây lấy từ Docker Compose, MinIO không pin version.
- Không có DB connection/runtime schema introspection trong lần phân tích; bảng được đối chiếu từ Entity, `schema.sql` và migration scripts. Một số schema nền phụ thuộc Hibernate `ddl-auto=update`.
- Không tìm thấy Flyway/Liquibase, formatter/linter config, `CONTRIBUTING`, merge strategy hoặc quy trình code review chính thức.
- Không tìm thấy Java-side Redis queue, Redis channel/key cho AI dispatch, dead-letter queue transport, message serialization cho enqueue, hay AI worker implementation. HTTP endpoint và callback được xác định từ Java source.
- Các `BusinessException` error code được viết tại throw sites thay vì registry trung tâm; message có thể khác theo call site và có thể chứa giá trị động.
- Không chạy test hoặc build theo yêu cầu giới hạn công việc ở phân tích và tạo báo cáo.
