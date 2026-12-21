# Bàn giao rate limiting của SmartRec

## Phạm vi và cách tích hợp

`RateLimitingFilter` giữ bucket theo IP và nhóm request trong mỗi JVM. Mỗi request tiêu thụ 1 token. Bucket bắt đầu đầy và nạp lại toàn bộ dung lượng theo chu kỳ 60 giây tính từ lúc tạo. Một IP có thể gửi hai đợt gần nhau nếu chúng nằm hai phía của mốc nạp. [Bucket4j 8.14.0](https://bucket4j.com/8.14.0/toc.html)

`SecurityConfig` tạo một filter trong `SecurityFilterChain` hiện có và đặt nó trước CORS, JWT và authorization. Request bị từ chối bởi một trong các bước sau vẫn tiêu thụ token của nhóm đã chọn nếu bucket còn token. Frame WebSocket sau khi upgrade, async/error redispatch do servlet xử lý và request gửi thẳng tới MinIO hoặc AI Engine nằm ngoài phạm vi quota này.

| Nhóm | Dung lượng mặc định mỗi IP trong mỗi JVM | Request được tính |
| --- | --- | --- |
| Chung | 25/phút, cấu hình qua `RATE_LIMIT_GENERAL_PER_MINUTE` | Login, đăng ký, health, WebSocket handshake, request thiếu hoặc sai xác thực trên tuyến upload/worker, preflight không hợp lệ/không được phép và các HTTP request còn lại. Đây là mức đồng bộ theo chỉ đạo mới; khác yêu cầu 10/phút của SCRUM-543 và cần owner cập nhật requirement. |
| CORS preflight hợp lệ | 25/phút, cấu hình qua `RATE_LIMIT_CORS_PREFLIGHT_PER_MINUTE` | OPTIONS có origin, method và headers được allow-list REST hiện hành cho phép. Bucket tách riêng theo IP; không thay đổi GENERAL. |
| Upload | 600/phút, cấu hình qua `RATE_LIMIT_UPLOAD_PER_MINUTE` | JWT người dùng đã qua kiểm tra chữ ký, hạn sử dụng và phiên bản token trong DB. Áp dụng cho các tuyến upload `POST /upload/{check-duplicate,presign,prepare,complete,discard,init,chunk,merge,pause,resume,cancel}`, `POST /meetings/upload` và `GET/HEAD /upload/status`. |
| Worker | 300/phút, cấu hình qua `RATE_LIMIT_WORKER_PER_MINUTE` | `GET/HEAD /jobs/{jobId}` và các `POST` heartbeat, job callback, AI result, STT callback, AI usage và slide metadata khi token nội bộ khớp chính sách của controller tương ứng. |

Filter dùng kết quả đọc JWT từ `JwtAuthenticationFilter` để chọn nhóm upload. JWT filter tái sử dụng kết quả cho đúng request rồi áp dụng Security Context như bình thường. JWT khách, JWT sai hoặc JWT phiên bản cũ dùng quota chung. Việc phân nhóm worker chỉ chọn bucket và không thay thế kiểm tra token, quyền workspace, execution ID hay dữ liệu tại controller/service. Preflight hợp lệ dùng cùng allow-list origin/method/header với Spring CORS và được cache 60 giây trên các tuyến REST.

Frontend hiện không tự giới hạn số request theo phút. Axios chỉ đọc phản hồi 429, `Retry-After` và hiển thị thông báo cho người dùng; quota được thực thi ở Backend.

Khi bucket hết token, filter trả HTTP 429 với JSON UTF-8 theo `ErrorResponseDTO` gồm `code: TOO_MANY_REQUESTS`, `message`, `detail: []` và `timestamp`. `Retry-After` lấy từ thời gian nạp do Bucket4j tính và làm tròn lên theo giây. Response có `Cache-Control: no-store` và dùng chính sách CORS hiện có để cho origin được phép đọc lỗi và `Retry-After`.

## IP và lưu trữ

- Mặc định lấy `getRemoteAddr()` từ kết nối trực tiếp. Chuẩn hóa IPv6 và IPv4 ánh xạ trong IPv6 trước khi tra bucket. `Forwarded`, `X-Forwarded-For` và `X-Real-IP` do client gửi không ảnh hưởng đến quota ở cấu hình mặc định.
- Khi triển khai sau proxy hoặc load balancer, đặt `server.forward-headers-strategy=native` và `server.tomcat.remoteip.internal-proxies` thành biểu thức khớp chính xác IP của các proxy cần tin cậy. Proxy biên phải loại các header chuyển tiếp do client gửi rồi tạo lại từ kết nối thật. Chỉ các proxy được quản lý mới nên gửi vào cổng backend trên đường đi này. Nếu proxy gửi duy nhất `X-Real-IP` đã được ghi đè, đặt thêm `server.tomcat.remoteip.remote-ip-header=X-Real-IP`. Giá trị mặc định `(?!)` không khớp IP nào. [Spring Boot 3.1.5](https://docs.spring.io/spring-boot/docs/3.1.5/reference/html/howto.html#howto.webserver.use-behind-a-proxy-server), [Tomcat Remote IP Valve](https://tomcat.apache.org/tomcat-10.1-doc/config/valve.html#Remote_IP_Valve)
- Bucket không hoạt động trong 2 phút được dọn khi có request kế tiếp. Giới hạn 100.000 bucket mỗi JVM. Khi bảng đầy, IP mới nhận HTTP 503 trong lúc quota của IP đã có bucket tiếp tục được áp dụng. Thiết kế này giữ bộ nhớ có giới hạn và tránh cấp lại token sớm khi bảng đầy.
- Repo Compose định nghĩa các dịch vụ phụ trợ, không khai báo cụm Java backend. Lưu trong bộ nhớ phù hợp với một JVM và reset khi JVM khởi động lại. Redis hiện cấp hạ tầng cho upload session, các giới hạn dành riêng cho link chia sẻ và xử lý job. Với nhiều JVM mà vẫn cần quota chung, có thể dùng Redis hiện có sau khi thống nhất namespace riêng và chính sách khi Redis gián đoạn. Hai client chung IP NAT hoặc proxy chưa cấu hình chia sẻ cùng quota theo IP.

## Tệp bàn giao

| Tệp | Thay đổi |
| --- | --- |
| `pom.xml` | Thêm `com.bucket4j:bucket4j_jdk17-core:8.14.0` và khai báo trực tiếp Guava `32.1.3-jre`, cùng phiên bản đã có qua MinIO, để chuẩn hóa IP. |
| `src/main/java/com/example/smartrec/security/RateLimitingFilter.java` | Bucket theo IP, refill, dọn bucket, HTTP 429 và xử lý khi hết chỗ lưu bucket. |
| `src/main/java/com/example/smartrec/security/RateLimitPolicy.java` | Chọn quota theo tuyến HTTP và thông tin xác thực đã kiểm tra. |
| `src/main/java/com/example/smartrec/security/JwtAuthenticationFilter.java` | Dùng chung logic kiểm tra JWT và tái sử dụng kết quả đã đọc cho request upload. |
| `src/main/java/com/example/smartrec/config/SecurityConfig.java` | Gắn filter vào chain hiện có, expose `Retry-After`, cấu hình quota preflight và cache preflight 60 giây. |
| `src/main/java/com/example/smartrec/config/WebSocketConfig.java` | Dùng chung allow-list REST cho WebSocket handshake. |
| `src/main/resources/application.yml` | Giá trị quota general/preflight/upload/worker và cấu hình forwarded header mặc định. |
| `Frontend/smartrec-frontend/package.json` | Cố định Vite ở port 5173 với `--strictPort`. |
| `src/test/java/com/example/smartrec/security/RateLimitingFilterTest.java` | Test quota bằng đồng hồ giả, chuẩn hóa IP, dọn bucket và đồng thời. |
| `src/test/java/com/example/smartrec/security/RateLimitingSecurityTest.java` | Test qua Spring Security, JWT, CORS và controller thật với service giả lập. |
| `src/test/java/com/example/smartrec/security/RateLimitingProxyIntegrationTest.java` | Test native forwarding qua Tomcat nhúng với peer được tin cậy và peer không được tin cậy. |
| `src/test/java/com/example/smartrec/controller/ControllerTestMvc.java`, `ExportReportControllerTest.java`, `MeetingReviewSaveControllerTest.java`, `ReviewSaveMockControllerTest.java` | Tạo IP riêng cho mỗi ca hồi quy độc lập trong các lớp dùng chung Spring context. |
| `docs/RATE_LIMITING_HANDOVER.md` | Cấu hình, bằng chứng kiểm thử và tiêu chí nghiệm thu. |

## Giới hạn của luồng nghiệp vụ

Upload qua `/upload/chunk` gửi một HTTP request cho mỗi phần 5 MiB. Quota 600 đủ cho khoảng 410 chunk của một tệp 2 GiB cùng các request điều khiển thông thường. Worker gửi heartbeat mặc định mỗi 12 giây cho mỗi job và dùng chung bucket worker theo IP cùng callback và các job khác. Nhiều upload hoặc worker đi qua cùng IP vẫn có thể nhận 429. Các mức mặc định là giá trị cấu hình ban đầu dựa trên giao thức hiện có, chưa được đo bằng benchmark. Có thể chỉnh theo lưu lượng triển khai thực tế.

Request vào tuyến upload có thể phải xác minh chữ ký và phiên bản JWT trước khi chọn được quota. Rate limit ngăn request quá quota đến controller nhưng bước phân nhóm vẫn có chi phí xác thực. Tập hợp tuyến worker và cách đọc token cần được cập nhật cùng controller nếu hợp đồng worker thay đổi.

## Kiểm thử

Focused build hiện tại biên dịch thành công bằng Maven Wrapper và Java 17.0.18 (`javac --release 17`).

| Kiểm tra | Kết quả | Bằng chứng |
| --- | --- | --- |
| Refill và `Retry-After` | PASS | Hết 25 token GENERAL trả 429, còn 500 ms trả `Retry-After: 1`, đúng 60 giây có lại 25 token. |
| Chuẩn hóa địa chỉ | PASS | IPv6 tương đương và IPv4 ánh xạ cùng IP dùng chung bucket tương ứng. |
| Dọn bucket và giới hạn bộ nhớ | PASS | IP mới nhận 503 khi bảng đầy, IP hiện có vẫn 429 và IP mới được nhận sau khi bucket cũ hết hạn. |
| Request đồng thời | PASS | 32 request cùng IP với đồng hồ cố định, đúng 25 được phép. |
| Vị trí và số lần đăng ký filter | PASS | Một filter trong Spring Security trước CORS, JWT và authorization, không có bean filter được đăng ký ở servlet. |
| Login, đăng ký, hai IP và JSON 429 | PASS | 25 login đi đến controller, login thứ 26 trả 429 dù đổi forwarded headers, IP khác đăng ký thành công. JSON dùng DTO và có CORS, `Retry-After`. |
| CORS và request bị từ chối | PASS | Preflight hợp lệ dùng bucket riêng 25/phút, 429 có CORS/Retry-After; request thường và preflight bị từ chối vẫn dùng GENERAL. |
| JWT và upload đã xác thực | PASS | JWT người dùng hợp lệ gọi API User và gửi 12 chunk với quota test 12 dù quota chung đã hết. Chunk thứ 13 không gọi service. JWT sai và phiên bản cũ dùng quota chung. |
| Worker đã xác minh | PASS | Với quota test 12, đọc job, heartbeat và callback đã xác thực đi đến controller. Callback quá quota nhận 429. Token sai và token đúng trên tuyến health dùng quota chung. |
| Tomcat với proxy tin cậy | PASS | Peer có trong allowlist, IP thật khác nhận bucket mới. Header đứng trước địa chỉ client do proxy chuyển tiếp không đổi bucket. |
| Tomcat với peer ngoài allowlist | PASS | Thay forwarded IP vẫn nhận 429 sau 25 request từ cùng kết nối. |

Focused verification hiện tại dùng `./mvnw -o -B -Dtest=RateLimitingSecurityTest,RateLimitingFilterTest,WordExporterServiceTest,MeetingWordExportServiceImplTest,MeetingReportPreviewServiceImplTest test`: 28 tests, 0 failures, 0 errors. Trong đó 25 login đi đến controller và request thứ 26 bị 429; 25 CORS preflight độc lập đi qua và preflight thứ 26 bị 429. `RateLimitingFilterTest` kiểm tra refill, Retry-After, IP normalization, giới hạn bucket và 25 request đồng thời được phép.

| Hồi quy | Kết quả | Bằng chứng |
| --- | --- | --- |
| Login, đăng ký, API User, JWT | PASS | Controller và Security thật qua MockMvc, service/repository giả lập. `UserServiceImplTest` pass 6/6. |
| Review, phân quyền và export | PASS | `MeetingReviewSaveControllerTest` 18/18, `ReviewSaveMockControllerTest` 12/12, `ExportReportControllerTest` 8/8. Các ca độc lập được cấp IP riêng trong test. |
| Job, AI callback và WebSocket progress ở mức component | PASS | `JobLifecycleTest` 26/26, `AIInferenceControllerTest` 4/4, `SttCallbackControllerTest` 2/2, `WebSocketProgressTest` 3/3. |
| Transcript, audit/review export và SQL analytics trên PostgreSQL 15 tạm | PASS | `TranscriptRepositorySearchIntegrationTest` 1/1, `MeetingAuditLogServiceIntegrationTest` 18/18 và `AIUsageAnalyticsServiceIntegrationTest` 7/7. Analytics cần schema snapshot có trong repo. Lần chạy đầu trên schema Hibernate báo 7 lỗi fixture vì cột `users.user_code` có quy tắc null khác. Log lần chạy cuối nằm trong `target/rate-limit-postgres-final.log` và `target/rate-limit-postgres-snapshot.log`. |
| Suite Maven mặc định | FAIL | Trước thay đổi 353 ca, 3 failure, 6 error, 27 skip. Sau thay đổi 364 ca, 328 pass, cùng 3 failure, 6 error và 27 skip. 9 lỗi có sẵn thuộc `MeetingResultsControllerTest` (1), `AIResultServiceImplTest` (1), `ChunkUploadTimingTest` (1) và `SingleUploadFingerprintTest` (6). |
| AI live và E2E Upload → AI Processing → Review → Export | BLOCKED | Ca AI live cần `SMARTREC_LIVE_LLM_TEST`, token nội bộ dành cho kiểm thử và AI Engine có model đang chạy. Chưa có lượt chạy đầy đủ với Frontend, worker, MinIO và media kiểm thử trong cùng môi trường cô lập. |

Trong 27 ca skip ở suite mặc định, 26 ca PostgreSQL đã chạy riêng với `-Dsmartrec.integration=true`. `git diff --check` hoàn tất không có lỗi whitespace.

## Tiêu chí nghiệm thu

| ID | Kết quả | Bằng chứng |
| --- | --- | --- |
| AC01 | PASS | Dùng `SecurityConfig` và Spring Security chain hiện có. |
| AC02 | PASS | Có `RateLimitingFilter.java` và đã biên dịch. |
| AC03 | PASS | GENERAL 25 token/phút/IP theo chỉ đạo đồng bộ mới, cấu hình qua `RATE_LIMIT_GENERAL_PER_MINUTE`; CORS preflight hợp lệ có quota riêng 25/phút/IP. Upload và worker giữ nguyên quota. Đây là deviation cần cập nhật SCRUM-543. |
| AC04 | PASS | Test tách IP, chuẩn hóa địa chỉ và các nhóm quota. |
| AC05 | PASS | HTTP 429 khi cạn token, controller và service không nhận request đó. |
| AC06 | PASS | JSON theo `ErrorResponseDTO`, không có trace, exception hoặc path trong response kiểm thử. |
| AC07 | PASS | Test xác nhận thứ tự chain và filter chỉ có một lần đăng ký. |
| AC08 | PASS | Các test JWT, quyền truy cập và regression review/export đi qua Spring Security đã pass. |
| AC09 | PASS | Dùng cấu hình Security, JWT, CORS và Redis infrastructure hiện có theo phạm vi ở trên. |
| AC10 | BLOCKED | Có kết quả test thực tế, gồm 11 test rate limiting và 26 test tích hợp PostgreSQL pass. Ca AI live vẫn thiếu môi trường kiểm thử. |
| AC11 | BLOCKED | Upload và worker đi qua Security với quota riêng trong test. E2E toàn luồng với dịch vụ thật chưa được xác nhận. |
| AC12 | PASS | Tài liệu này liệt kê tệp, cấu hình, test, bằng chứng và giới hạn. |
