# SmartRec Frontend — Production Environment Config & Handover Package (Draft)

- **Dự án:** SmartRec — Smart AI Meeting Assistant
- **Nhóm thực hiện:** C1SE.15 (Trần Hồng Minh, Nguyễn Văn Quyền, Trần Văn Nam, Trần Hữu Bách Khoa, Nguyễn Ngọc Yến Nhi)
- **Mã Task:** `6.11` — `[FE WORKSPACE & BA] Production Environment Config & Handover Package Prep`
- **Phạm vi bàn giao:** Frontend Application (`Frontend/smartrec-frontend`)
- **Phiên bản dự thảo:** `v1.0.0-rc1` (Handover Package Draft — trình Mentor nghiệm thu)
- **Ngày cập nhật:** `01/12/2026`

---

## 1. Tổng quan Kiến trúc & Ngăn xếp Công nghệ (Frontend)

| Hạng mục | Công nghệ / Phiên bản | Vai trò |
| :--- | :--- | :--- |
| **UI Framework** | React `18.2.0` + React Router DOM `6.22.0` | SPA Client-side Routing & Component UI |
| **Build Tool** | Vite `5.1.4` (`npm run build`) | Bundler Production, ES Modules, Static Asset Hashing |
| **State Management** | Zustand `4.5.7` + React Context (`AuthProvider`) | Global Toast Store, Upload State, Session & Role State |
| **Networking & Realtime** | Axios `1.6.7`, SockJS `1.6.1`, STOMP `2.3.3` | REST API Client, 401/403/429 Interceptors, Job Progress Realtime |
| **Styling & UI** | TailwindCSS `3.4.1`, Ant Design `5.29.3`, Chart.js `4.6.1`, Video.js `8.10.0` | Giao diện Dark Glass Workspace, biểu đồ FinOps/Usage, trình phát media |
| **File Integrity** | `hash-wasm`, `spark-md5`, Web Worker (`fileSha256Worker.js`) | Tính checksum SHA-256 & tải lên chunked tệp dung lượng lớn |

---

## 2. Cấu hình Môi trường Production (`VITE_*`)

Toàn bộ cấu hình runtime Frontend được tập trung tại **`src/config/env.js`** (kèm khai báo kiểu tại **`src/vite-env.d.ts`**) và kiểm định trước khi build bằng lệnh `npm run verify:prod-env`.

### 2.1. Bảng đặc tả Biến môi trường

| Tên biến | Bắt buộc (Prod) | Giá trị mặc định (Dev) | Mô tả & Quy tắc Production |
| :--- | :---: | :--- | :--- |
| `VITE_APP_NAME` | Không | `SmartRec` | Tên hiển thị ứng dụng. |
| `VITE_APP_VERSION` | Không | `1.0.0` | Phiên bản phát hành (Semantic Versioning). |
| `VITE_APP_ENV` | **Có** | `development` | Đặt `production` cho bản phát hành thật (`staging` cho kiểm thử). |
| `VITE_API_BASE_URL` | **Có** | `http://localhost:8082/api/v1` | URL gốc REST API Backend. **Bắt buộc dùng HTTPS**, không dùng `localhost`, không có dấu `/` cuối. |
| `VITE_WS_URL` | Khuyến nghị | Tự suy diễn `<origin>/ws-stomp` | Endpoint SockJS/STOMP realtime. Nên khai báo rõ trên Production nếu đi qua Reverse Proxy. |
| `VITE_API_TIMEOUT_MS` | Không | `50000` | Timeout mặc định cho Axios (`5000` – `300000` ms). Các tác vụ tải tệp lên MinIO qua `storageClient` không giới hạn timeout (`timeout: 0`). |
| `VITE_GOOGLE_CLIENT_ID` | Tùy chọn | `""` | Google OAuth 2.0 Public Client ID đã đăng ký Authorized JavaScript Origins cho tên miền Production. |
| `VITE_ENABLE_DEBUG_EVENTS` | **Có** | `true` (Dev) / `false` (Prod) | Đặt `false` trên Production để vô hiệu hóa toàn bộ sự kiện mô phỏng DevTools (`smartrec:simulate-*`). |

### 2.2. Quy tắc Bảo mật Biến môi trường (Zero-Secret Frontend Policy)
- **Tuyệt đối không** đưa JWT secret, mật khẩu database, MinIO secret key, Hugging Face token (`hf_*`), OpenAI/Gemini API key (`sk-*`, `AIza*`) vào bất kỳ biến `VITE_*` nào vì Vite sẽ nhúng tĩnh giá trị vào bundle JavaScript phía trình duyệt.
- Bộ kiểm định `validateProductionEnv()` trong `src/config/env.js` và script `scripts/verify-prod-env.mjs` sẽ **chặn fail build** nếu phát hiện tên biến hoặc giá trị mang dấu hiệu bí mật hoặc trỏ về `localhost`.
- File `.env` và `.env.production` chứa cấu hình môi trường thực tế **không commit lên Git**; chỉ commit `.env.example` và `.env.production.example`.

---

## 3. Quy trình Build & Triển khai Production

### 3.1. Triển khai Static SPA (Nginx)
```bash
cd Frontend/smartrec-frontend

# 1. Tạo cấu hình production từ file mẫu và điền domain thật
cp .env.production.example .env.production

# 2. Kiểm định hợp lệ cấu hình Production & kiểm tra đủ tệp bàn giao
npm run verify:prod-env

# 3. Cài đặt phụ thuộc cố định theo lockfile & chạy toàn bộ Automation Tests
npm ci
npm test

# 4. Biên dịch gói Production vào thư mục dist/
npm run build
```
- Cấu hình Nginx chuẩn đi kèm: **[`nginx.production.conf`](./nginx.production.conf)**
  - Hỗ trợ React Router client-side routing (`try_files $uri $uri/ /index.html`).
  - Nén Gzip cho JS/CSS/JSON/SVG.
  - Cache bất biến `1 năm` (`immutable`) cho `/assets/*` và `no-store, no-cache` cho `index.html`.
  - Bật sẵn Security Headers (`X-Frame-Options`, `X-Content-Type-Options`, `Referrer-Policy`, `Permissions-Policy`) và endpoint healthcheck `/healthz`.

### 3.2. Triển khai bằng Docker (Multi-Stage)
Sử dụng file **[`Dockerfile.production`](./Dockerfile.production)** (`node:20-alpine` → `nginx:1.27-alpine`):
```bash
docker build -f Dockerfile.production \
  --build-arg VITE_API_BASE_URL=https://api.smartrec.example.com/api/v1 \
  --build-arg VITE_WS_URL=https://api.smartrec.example.com/ws-stomp \
  --build-arg VITE_GOOGLE_CLIENT_ID=<YOUR_PUBLIC_GOOGLE_CLIENT_ID> \
  --build-arg VITE_ENABLE_DEBUG_EVENTS=false \
  -t smartrec-frontend:1.0.0 .

docker run -d -p 8080:80 --name smartrec-fe smartrec-frontend:1.0.0
```

---

## 4. Danh mục Phân hệ & Tài sản Bàn giao (Sprint 1 – Sprint 6)

| Phân hệ | Đường dẫn / Thành phần chính | Trạng thái kiểm chứng |
| :--- | :--- | :--- |
| **Xác thực & Phân quyền** | `AuthProvider.jsx`, `RequireAuth.jsx`, `LoginPage.jsx`, `RegisterPage.jsx`, `ForgotPasswordPage.jsx`, `ProfilePage.jsx` | Hỗ trợ Email/Password, Google OAuth, đồng bộ đa tab (`BroadcastChannel`), Role Guard |
| **Quản lý Tệp & Tải lên Lớn** | `UploadPage.jsx`, `LargeFileUploadPage.tsx`, `FileManagerPage.jsx`, `TrashPage.jsx`, `fileSha256Worker.js` | Chunked upload, SHA-256 Web Worker, khôi phục tải lên, quản lý thư mục & thùng rác |
| **Không gian Làm việc & Realtime** | `WorkspacePage.jsx`, `websocketService.js`, `RealtimeStepper.jsx` | Theo dõi tiến trình AI 4 chặng, Pause/Resume/Cancel/Retry Job, bỏ hoàn toàn `window.alert` |
| **Chi tiết Cuộc họp & Giải thích AI** | `MeetingDetailPage.jsx`, `MeetingDetail.jsx`, `ExplainabilityDrawer.jsx`, `ShareMeetingModal.jsx` | Đồng bộ Transcript–Audio/Video, đổi tên Speaker, dẫn chứng timestamp, chia sẻ có passcode |
| **Xuất Biên bản & Tài liệu** | `DocumentExportPage.jsx`, `ExportModal.jsx`, `LivePreviewExporter.jsx`, `docxGeneratorService.js` | Xem trước A4 trực tiếp & xuất DOCX/PDF |
| **Quản trị AI & Hạ tầng Lưu trữ** | `ModelGovernancePage.jsx`, `StorageAdminPage.jsx`, `loraPocGateService.js`, `artifactRetentionValidator.js` | Model Registry, AI Usage FinOps Dashboard, LoRA/PEFT PoC Gate, Storage Orphan Alerts |
| **Production Error & Resilience UI** | `ToastContainer.jsx`, `toastStore.js`, `rateLimitPolicy.js`, `SessionExpiryHandler.jsx`, `interceptors.js` | Global Toast (4 loại, dedupe, pause-on-hover), HTTP `429` live countdown Toast, Axios `401` single-flight refresh & auto-redirect giữ `returnUrl` |

---

## 5. Checklist Kiểm thử & Nghiệm thu Bàn giao (Pre-Go-Live Checklist)

### 5.1. Kiểm thử tự động (Automation Test Suite)
Chạy không cần trình duyệt:
```bash
cd Frontend/smartrec-frontend
npm run verify:prod-env
npm test
npm run build
```
- [x] `verify:prod-env` xác nhận đủ 6 tệp cấu hình/bàn giao và không rò rỉ biến bí mật.
- [x] `src/test/prodEnvConfig.test.js`: Kiểm thử cấu hình môi trường & validator Production.
- [x] `src/test/axios401Interceptor.test.js`: Kiểm thử Axios `401` single-flight refresh, retry loop guard, dedupe `session-expired`, bypass `/api/auth/login`, phục hồi `returnUrl`.
- [x] `src/test/rateLimitToast.test.js`: Kiểm thử HTTP `429` parser `Retry-After` / `X-RateLimit-Reset`, quota, countdown & chống spam burst.
- [x] `src/test/toastAndSessionExpiry.test.js` & `src/utils/toastPolicy.test.js`: Kiểm thử Toast Store, redaction bảo mật, chống Open Redirect.
- [x] Toàn bộ contract tests & unit tests nghiệp vụ (Upload, Meeting Results, Explainability, Realtime Stepper, Share Management, Storage Alerts, Artifact Retention, LoRA PoC Gate).

### 5.2. Checklist Nghiệm thu Môi trường thật (Staging / Production Smoke Test)
- [ ] Truy cập trang chủ qua HTTPS không có lỗi Mixed Content trên Chrome DevTools Console.
- [ ] F5 trực tiếp tại một deep link (ví dụ `/workspace` hoặc `/meeting/<id>`) không bị lỗi `404 Not Found` (Nginx SPA fallback hoạt động).
- [ ] Đăng nhập thành công → Token chỉ lưu trong `sessionStorage`, không ghi log ra Console.
- [ ] Kiểm tra CORS cho phép đúng Origin Frontend gửi kèm credentials (`withCredentials: true`).
- [ ] Kiểm tra kết nối WebSocket `/ws-stomp` nâng cấp thành công qua Reverse Proxy (`Upgrade` / `Connection`).
- [ ] Kiểm tra kịch bản hết hạn token (`401`) → Tự động refresh hoặc mở `SessionExpiryHandler` chuyển về `/login` và quay lại đúng trang cũ sau khi đăng nhập.
- [ ] Kiểm tra kịch bản gửi quá nhiều yêu cầu (`429`) → Hiển thị Toast `HTTP 429` kèm đếm ngược `Retry-After`.

---

## 6. Sổ tay Xử lý Sự cố nhanh (Production Runbook)

| Triệu chứng | Nguyên nhân thường gặp | Cách xử lý |
| :--- | :--- | :--- |
| **F5 tại `/workspace` ra lỗi 404 Nginx** | Thiếu cấu hình fallback SPA | Áp dụng `try_files $uri $uri/ /index.html;` từ `nginx.production.conf`. |
| **Toast hiện "Mất kết nối máy chủ" ngay khi mở app** | Sai `VITE_API_BASE_URL` hoặc Backend chưa mở CORS cho Origin mới | Kiểm tra lại `.env.production`, build lại `dist/`, kiểm tra header `Access-Control-Allow-Origin` phía Reverse Proxy/Backend. |
| **Nút Google Login không hiện** | Thiếu `VITE_GOOGLE_CLIENT_ID` hoặc domain chưa whitelist trên Google Cloud Console | Bổ sung Client ID công khai vào `.env.production` và đăng ký Authorized JavaScript Origins. |
| **Realtime tiến trình không tự cập nhật** | Reverse Proxy chặn WebSocket upgrade tới `/ws-stomp` | Đảm bảo Reverse Proxy chuyển tiếp header `Upgrade` & `Connection: upgrade` và `VITE_WS_URL` trỏ đúng HTTPS/WSS. |
| **Trình duyệt vẫn giữ bản giao diện cũ sau khi deploy** | `index.html` bị cache ở CDN/Nginx | Giữ header `Cache-Control: no-store, no-cache, must-revalidate` cho `index.html` và chỉ cache dài hạn `/assets/*`. |

---

## 7. Xác nhận Bàn giao (Handover Sign-off)

| Vai trò | Phụ trách | Trạng thái | Ghi chú |
| :--- | :--- | :---: | :--- |
| **Frontend Lead / Dev** | Trần Hồng Minh | Ready for Review | Đã hoàn thiện cấu hình môi trường Production, scripts kiểm định & Automation Tests |
| **Business Analyst / Docs** | Nguyễn Văn Quyền | In Review | Rà soát danh mục tính năng & tài liệu bàn giao nghiệm thu |
| **Reviewer / Approver** | Mentor | Pending Sign-off | Duyệt bản thảo gói bàn giao (`Handover Package Draft`) |

