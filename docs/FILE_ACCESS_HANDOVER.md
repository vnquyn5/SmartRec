# Tạm cấp quyền truy cập file cuộc họp

## Contract

- `GET /meetings/{id}/download-url` và `POST /meetings/{id}/access-token` yêu cầu JWT owner hợp lệ. Service kiểm tra meeting ownership, trạng thái media `UPLOADED` và object hiện còn trong MinIO.
- `GET /meetings/files/access?token=...` cho phép request không có JWT vì token là bearer credential. Service xác minh chữ ký HMAC, thời hạn, meeting owner hiện tại, media status và object key đang gắn với meeting trước khi đọc object.
- Token ràng buộc `meetingId`, `userId`, `objectKey`, `purpose`, `iat` và `exp`. TTL cho phép cấu hình trong khoảng mặc định 60–3600 giây. Token dùng lại được đến khi hết hạn; `jti` phục vụ nhận diện trong log, chưa có persistence để thu hồi hoặc đánh dấu đã dùng.
- Object được tải từ MinIO bằng backend credential. Các bucket vẫn giữ private; Compose đặt anonymous access thành `none`.

## Secret cấu hình

Đặt `FILE_ACCESS_TOKEN_SECRET` riêng, tối thiểu 32 byte UTF-8. Ứng dụng không dùng JWT secret làm giá trị dự phòng. Khi secret thiếu hoặc quá ngắn, hai endpoint cấp/xác minh token trả lỗi `FILE_ACCESS_TOKEN_UNAVAILABLE` và không truy cập file.

Không lưu secret trong repository hoặc tài liệu này. Việc thêm biến vào môi trường chạy hiện tại cần được thực hiện khi cấu hình môi trường tích hợp.

## Verification

Focused tests kiểm tra JWT bắt buộc cho endpoint cấp token, redemption có `Cache-Control: no-store`, chữ ký sai, token hết hạn, object đã bị xóa, meeting đổi owner, TTL và secret yếu. Không cần migration hoặc thay đổi database schema.
