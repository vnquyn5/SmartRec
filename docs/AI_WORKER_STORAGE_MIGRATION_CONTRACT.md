# AI Worker contract for migrated media

Phạm vi tài liệu này là thay đổi Backend và phần tích hợp cần nhóm AI thực hiện. Source code, test và pipeline AI không được thay đổi trong task Backend.

## Endpoint

Worker dùng endpoint nội bộ hiện có:

    POST /api/v1/jobs/{jobId}/heartbeat

Request không có body. Worker truyền headers hiện có cùng chế độ chọn vị trí:

    X-Internal-Token: <server-managed internal token>
    X-Execution-Id: <active worker execution UUID>
    X-SmartRec-Media-Location: v1-input

X-Internal-Token vẫn bắt buộc, so khớp với secret Backend, và không được truyền vào URL ký hoặc ghi log. X-Execution-Id phải thuộc execution hiện hành. Backend chỉ cấp media URL sau khi heartbeat xác nhận lease có hiệu lực.

## Response

Với media ở nguồn MinIO, Backend giữ payload hiện hành. Trường bổ sung có giá trị null được lược bỏ.

Với media đã chuyển và Worker yêu cầu v1-input, response thành công thêm hai trường này:

    {
      "jobId": "existing-job-uuid",
      "meetingId": "existing-meeting-uuid",
      "objectKey": "existing/object/key.mp3",
      "status": "PROCESSING",
      "executionAllowed": true,
      "storageLocation": "configured-target-alias",
      "mediaDownloadUrl": "short-lived-signed-get-url"
    }

Backend tạo URL sau khi xác nhận media còn ở trạng thái UPLOADED, execution được cho phép và object thuộc vị trí được cấu hình. URL có TTL tối đa 60 giây, luôn ngắn hơn thời gian lease còn lại. Khi lease không được cấp, executionAllowed là false và Worker không tải media. mediaDownloadUrl được bỏ qua trong heartbeat thông thường. Response heartbeat đặt Cache-Control: no-store.

Backend không gửi credential, endpoint quản trị hoặc bucket đích cho Worker. URL ký là bearer capability ngắn hạn. Không log, cache bền vững hoặc đưa URL vào exception, task metadata hay telemetry. Worker nên bắt đầu tải ngay sau heartbeat đã cấp lease, stream vào file tạm trong workspace kiểm soát, kiểm tra tải hoàn chỉnh rồi mới chuyển file cho pipeline.

## Backward compatibility và rollout

Client cũ tiếp tục hoạt động với media có storageLocation null và đọc MinIO theo objectKey. Nếu media đã chuyển mà heartbeat không khai báo header hỗ trợ, Backend không cấp lease chạy cho Job chứa media đó. Điều kiện này chặn Worker cũ xử lý nhầm object cùng key ở bucket nguồn.

Triển khai hỗ trợ Backend trước. Nhóm AI cập nhật Worker để gửi X-SmartRec-Media-Location: v1-input khi heartbeat đầu tiên cần media, kiểm tra storageLocation, tải mediaDownloadUrl an toàn, và duy trì đọc MinIO cũ khi location bị lược bỏ. Triển khai và kiểm tra Worker cập nhật cùng Backend trong cửa sổ chuyển có kiểm soát. Chỉ cutover sau khi bài kiểm thử Worker xác nhận tải byte từ target đã cấu hình. Hoãn cutover nếu Worker chưa được cập nhật.

## Lỗi

| Tình trạng | Backend | Hành vi Worker cần dùng |
|---|---|---|
| Token nội bộ sai hoặc thiếu | 401 Unauthorized | Không retry bằng token trong URL. Báo lỗi cấu hình nội bộ đã lọc |
| Execution ID thiếu | 400 Bad Request | Không tải media |
| Job không tồn tại | Response xử lý lỗi hiện hành của Backend | Dừng task như lỗi terminal đã biết |
| Execution lease không được cấp | 200 OK, executionAllowed: false, không có URL | Dừng tại checkpoint. Không tải object nguồn dự phòng |
| Storage không cấu hình hoặc không ký được URL | 503 Service Unavailable, mã lỗi tổng quát | Dùng chính sách retry storage hiện hành. Không ghi URL hoặc chi tiết provider |
| Signed GET bị hết hạn hoặc mạng tạm mất kết nối | HTTP tải GET từ storage | Xin heartbeat và URL mới sau khi lease còn hiệu lực. Worker không tự đổi bucket |

## Tình trạng xác minh

Các kiểm tra JUnit của Backend xác nhận cấp URL phụ thuộc execution lease, giới hạn TTL, URL không xuất hiện trong DTO toString và client cũ không nhận trường mới. Kiểm thử giao tiếp Python, kiểm tra streaming trong Worker và bài chạy end-to-end trên target đang NOT RUN do nằm ngoài phạm vi Backend và chưa có provider sandbox.
