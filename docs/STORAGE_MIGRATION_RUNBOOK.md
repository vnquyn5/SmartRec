# SmartRec Cross-Provider Migration

## Phạm vi và kiến trúc

Utility nội bộ dùng Spring Data JPA, PostgreSQL và MinIO SDK hiện có. Chạy một CLI cho một workspace đã được duyệt. Phạm vi mặc định của luồng copy là media `UPLOADED`. Upload, chunk đang chờ, slide, OCR và ghi AI artifact sử dụng đường lưu hiện hành.

| Thành phần | Vai trò |
|---|---|
| `MediaMigrationCommand`, `SmartRecApplication` | Entry point riêng, không khởi động web, scheduler, SQL init hoặc Hibernate DDL |
| `MediaMigration`, `MediaMigrationRun`, `MediaMigrationEntry` và các repository | Inventory có phân trang, mapping, tiến độ bền vững, copy, verify, báo cáo và giao dịch cập nhật tham chiếu |
| `ObjectStorage`, `MinioSourceStorage`, `StorageLocations` | Contract stream, metadata, ghi có điều kiện, xóa và ký GET. MinIO nguồn dùng alias `source`. Đích cần adapter được phê duyệt |
| `FileChecksumService` | Băm SHA-256 và đếm byte theo stream, cùng logic với upload |
| `MediaStorage`, `MeetingServiceImpl`, `MeetingProcessingServiceImpl`, `TrashServiceImpl`, `TrashPurgeScheduler` | Chọn vị trí cho download, playback, ZIP, kiểm tra đầu vào và purge. Quyền vẫn do các luồng nghiệp vụ hiện có kiểm tra |
| JobController, JobServiceImpl, WorkerJobControlResponse | Heartbeat xác thực nội bộ và execution lease có contract mở rộng. Tích hợp đọc URL của Worker cần chờ nhóm AI |

Object key và các ID giữ nguyên. `media_file.storage_location` null định tuyến về MinIO mặc định. Alias có giá trị được tra trong cấu hình server. `media_file.row_version` xác định phiên bản dòng trong inventory và phiên bản ghi bởi cutover. Rollback so sánh phiên bản đó và cập nhật cùng transaction với journal.

## Chuẩn bị sandbox

1. Xác nhận provider đích, cấu hình nguồn và đích, PostgreSQL sandbox, workspace và tập media với người có quyền. Dùng dữ liệu tổng hợp. CLI đọc cấu hình hiện có gồm `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`, `MINIO_ENDPOINT`, `MINIO_BUCKET`, `MINIO_ACCESS_KEY` và `MINIO_SECRET_KEY`. Lấy giá trị nhạy cảm từ cơ chế secret của môi trường. Cấp quyền đọc và stat cho nguồn. Quyền đích phục vụ tạo object theo điều kiện, stat, GET và ký GET. Quyền xóa trong vòng đời ứng dụng cần chọn theo chính sách dữ liệu đã duyệt.
2. Đăng ký adapter đích theo `ObjectStorage` trong ứng dụng và cấu hình CLI. Giữ binding của mỗi alias và bucket ổn định cho tới khi đóng run. Kiểm tra provider thực hiện điều kiện tạo mới cả khi ghi object nhỏ và khi hoàn tất multipart. Adapter phải gắn Run ID trong cùng thao tác công bố object và sử dụng revision có thể áp dụng vào GET có điều kiện. Các upload chưa hoàn tất cần được adapter phục hồi hoặc abort ở tầng provider. Kiểm tra URL playback với trình duyệt và URL đầu vào từ mạng Worker. Dùng adapter đã xác minh cho bước cutover.
3. Áp dụng [20261214_media_storage_migration.sql](../migrations/20261214_media_storage_migration.sql) bằng quy trình DB của sandbox trước khi triển khai Backend. Script thêm hai cột vào `media_file`, giữ các tham chiếu hiện có và tạo hai bảng journal. Journal có thể giữ lịch sử sau khi media bị purge. Phiên bản của các dòng cũ bắt đầu từ 0.
4. Triển khai Backend hỗ trợ routing và Worker hỗ trợ heartbeat mới trước mọi cutover. Chọn cửa sổ kiểm soát tác vụ ghi object, upload đã cấp URL, cleanup, trash/purge và xử lý Job liên quan. Xác nhận worker và đường dẫn phát ra trình duyệt kết nối được đích. Thống nhất vòng đời của bản nguồn và thời gian các URL cũ còn hiệu lực. Tránh triển khai lẫn Backend cũ và mới trong cửa sổ chuyển hoặc rollback.

## Lệnh vận hành

Tạo Run ID một lần. Dùng lại cùng Run ID, workspace, alias đích và tập MediaFile ID giữa các lệnh. Tham số cuối là danh sách UUID phân tách bằng dấu phẩy hoặc `all` nếu cả workspace đã được duyệt. Dùng đúng JAR đã build với adapter của sandbox.

```powershell
java -jar $migrationJar --media-migration inventory $migrationRun $migrationWorkspace $migrationTarget $migrationMedia
java -jar $migrationJar --media-migration copy      $migrationRun $migrationWorkspace $migrationTarget $migrationMedia
java -jar $migrationJar --media-migration verify    $migrationRun $migrationWorkspace $migrationTarget $migrationMedia
java -jar $migrationJar --media-migration report    $migrationRun $migrationWorkspace $migrationTarget $migrationMedia
```

- **Inventory và dry-run.** Đọc metadata theo trang và lưu snapshot vào journal. Dữ liệu object và tham chiếu đang phục vụ được giữ nguyên. Xem lỗi quyền, trạng thái, object thiếu, key dùng chung và sai metadata trước khi copy. Những dòng không thuộc workspace chỉ sinh mã lỗi, không lưu metadata của dòng đó.
- **Copy và resume.** Tính SHA-256 nguồn, ghi đích bằng điều kiện tạo mới và đọc lại bản đích. Lệnh `copy` cũng xác minh. Sau lỗi tạm thời, chạy lại bằng cùng Run ID. Nếu lần ghi trước đã hoàn tất, utility kiểm tra Run ID trên object và băm lại. Nếu object thuộc run khác hoặc bytes không khớp, journal báo lỗi để kiểm tra quyền sở hữu trước mọi thao tác xử lý tại đích.
- **Verify.** Băm lại nguồn và đích, so số byte và MIME. SHA-256 trong DB, nếu có, phải khớp bản nguồn. SHA-256 null được ghi nhận trong snapshot và dữ liệu được kiểm tra bằng kết quả băm độc lập ở hai kho. Verify không đổi checksum trong bản ghi media.
- **Report.** CLI ghi JSON tổng hợp theo Run ID. `activated` đếm tham chiếu đang ở đích. `rolledBack` đếm tham chiếu đã trở về nguồn. `unprocessed` đếm dòng chưa tới verify và chưa có lỗi được ghi. Các lỗi gần nhất của từng dòng nằm trong journal. Mã thoát `0` biểu thị lệnh chạy thành công, `1` biểu thị lỗi hoặc cutover chưa đạt, `2` biểu thị sai cú pháp.

Manifest chi tiết nằm trong hai bảng journal. Run giữ workspace, provider và bucket, entry lưu MediaFile ID, key chung của nguồn và đích, size, MIME, checksum DB, checksum nguồn, revision của đích và trạng thái. Chỉ xuất manifest qua quyền DB phù hợp. Báo cáo CLI dùng alias và mã lỗi. Giữ access key, secret key, token và URL ký ngoài các bản xuất và log.

Các giá trị kiểm tra từ fixture byte của unit test có thể dùng để đối chiếu các trường của manifest.

| Source key và target key | Size | SHA-256 nguồn và đích sau verify |
|---|---:|---|
| `original/key` | 14 | `ecc64ba5d7a198af0b4894caeeb43f7578af4caa44a69b71dc4b0f2b35a9448c` |

## Cutover

Chỉ chạy khi sandbox, adapter, phạm vi, Backend, Worker và cửa sổ vận hành đã được xác nhận. Cờ dưới đây xác nhận những điều kiện vận hành đó. Utility xác minh lại hai kho, kiểm tra active Job và kiểm tra phiên bản dòng dưới khóa trong transaction ngắn.

```powershell
java -jar $migrationJar --media-migration activate $migrationRun $migrationWorkspace $migrationTarget $migrationMedia --confirm-sandbox-ready
```

Sau lệnh, đối chiếu số dòng đã kích hoạt với số dòng dự kiến. Kiểm tra download, playback có Range, ZIP và một Job tổng hợp trên mỗi vị trí. Kiểm tra request bị từ chối với người dùng ngoài workspace, và kiểm tra một media vẫn ở nguồn. Lưu log đã lọc và SHA-256 đối chiếu vào bằng chứng của run.

## Rollback

```powershell
java -jar $migrationJar --media-migration rollback $migrationRun $migrationWorkspace $migrationTarget $migrationMedia --confirm-sandbox-ready
```

Rollback khóa run đối với các cutover tiếp theo, kiểm tra SHA-256 nguồn, vị trí hiện tại và phiên bản ghi bởi đúng run. Dòng đã sửa, bị xóa, có Job đang hoạt động hoặc có nguồn không còn đúng được báo lỗi. Có thể chạy lại rollback sau gián đoạn. Các object nguồn và đích được giữ lại. Quy trình xử lý bản lưu sau migration cần quyết định riêng.

Để quay về phiên bản ứng dụng trước routing, xác nhận toàn bộ media còn phục vụ có alias null, lưu journal cần thiết và hoàn thành việc quay lại Backend và Worker tương thích. Sau đó mới xem xét gỡ hai cột bổ sung và hai bảng journal theo quy trình DB đã duyệt.

## Tình trạng triển khai

Adapter đích, PostgreSQL sandbox và thông tin truy cập thật đang **BLOCKED**. Kiểm thử với mô hình giả lập chỉ chứng minh logic của utility và các ranh giới routing. Các lần chạy copy, cutover, rollback thật và xác minh vòng đời xóa trên provider vẫn cần bằng chứng từ sandbox. Contract Java cho nhóm AI được bàn giao tại [AI Worker storage migration contract](AI_WORKER_STORAGE_MIGRATION_CONTRACT.md). Backend có thể phát URL đọc ngắn hạn sau khi xác minh token nội bộ và execution lease. Worker hiện tại cần được cập nhật để yêu cầu contract và tải URL đó. Chặn cutover đến khi nhóm AI triển khai và xác minh luồng đọc. Backend giữ response tương thích cho media còn ở nguồn.

## Bằng chứng kiểm thử

| Kiểm thử | Kết quả | Bằng chứng cục bộ |
|---|---|---|
| Java migration, routing, download, playback, ZIP, purge, lease, compose và các regression được chọn | **PASS** — 83 test, Maven đóng gói thành công. Build chạy bằng JDK 22 với đích Java 17 | [Maven](../target/migration-java-backend-only.log) |
| CLI smoke từ JAR với đối số không hợp lệ | **PASS** — in cách dùng và trả mã 2 | [CLI](../target/migration-cli-backend-only.log) |
| Java regression upload mở rộng | **FAIL** — 7 lỗi tại `SingleUploadFingerprintTest` và `ChunkUploadTimingTest`, tái hiện trên commit gốc `672808ae` | [Upload regression](../target/migration-java-upload-regression.log) · [Baseline Java](../target/migration-baseline-672808ae/regression.log) |
| Contract heartbeat nội bộ phía Backend | **PASS** — kiểm tra lease, TTL URL, response và che URL khỏi toString | [JobLifecycleTest](../src/test/java/com/example/smartrec/service/JobLifecycleTest.java) |
| AI Worker đọc media đã chuyển | **NOT RUN** — code và test AI Engine ngoài phạm vi được giao | Nhóm AI cần triển khai theo [contract](AI_WORKER_STORAGE_MIGRATION_CONTRACT.md) |
| Adapter đích, schema trên PostgreSQL, multipart thực, cutover, rollback và đọc từ provider thật | **BLOCKED** — thiếu adapter và cấu hình sandbox được duyệt | Chưa có log tích hợp |

Lệnh Java của nhóm test PASS chạy từ thư mục Backend.

```powershell
mvn -o '-Dtest=MediaMigrationTest,MediaStorageTest,MeetingPlaybackTest,MeetingProcessingStartTest,MeetingListProjectionTest,ReviewSaveMockControllerTest,ExportReportControllerTest,JobLifecycleTest,RateLimitingSecurityTest,ChunkStageComposeTest,JobQueueServiceImplTest' package
```

Fixture `migration test` có 14 byte. `MediaMigrationTest` kiểm tra journal thu được SHA-256 `ecc64ba5d7a198af0b4894caeeb43f7578af4caa44a69b71dc4b0f2b35a9448c` và xác nhận cùng MediaFile ID, cùng key sau kích hoạt và rollback trên mô hình giả lập.

## Đối chiếu nghiệm thu

| Tiêu chí | Bằng chứng hiện có | Điều kiện còn thiếu |
|---|---|---|
| BR01 | Test theo dõi cùng MediaFile ID và key, Backend đọc đúng alias. Contract đọc Worker đã xác định | Chạy cutover trên sandbox và xác minh Worker đọc đích theo contract |
| BR02 | Kiểm tra workspace, trạng thái media, shared key, Job đang hoạt động và execution lease. Purge sử dụng vị trí hiện tại | Xác nhận vòng đời bản nguồn, quyền thật và artifact trên sandbox |
| BR03 | Tách kết quả PASS, FAIL và BLOCKED, có log và baseline | Hoàn tất bằng chứng sandbox trước khi nghiệm thu |
| TR01 | Tái sử dụng Spring Boot/JPA, PostgreSQL, MinIO SDK và heartbeat hiện có | Adapter cho provider đích được duyệt và tích hợp từ nhóm AI |
| TR02 | Run ID, allowlist, journal, SHA-256, chạy lại có điều kiện, khóa dòng và kiểm tra phiên bản | Kiểm tra ràng buộc ghi có điều kiện, multipart và role secret trên provider thực tế |
| TR03 | Test tái hiện timeout, copy dở, dừng tiến trình, checksum sai, lỗi DB và rollback có điều kiện bằng mock | Chạy lại các ca recovery trên PostgreSQL và storage sandbox thực tế |
