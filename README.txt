SMARTREC - Research and Development of a Multimodal AI Processing Model
on Audio and Video Stream Data
Nhóm thực hiện : C1SE.15 - International School, Duy Tan University
Đơn vị đồng hành: Trung tâm IT MobiFone

PHIÊN BẢN BÀN GIAO
  Kho mã nguồn      : https://github.com/vnquyn5/SmartRec
  Nhánh bàn giao    : dev
  Release tham chiếu: b023249f68e2094c6247c675700c5dcf51782c93
  Ngày bàn giao     : 25/12/2026
  Hệ thống chạy thử : https://smartrec.ap.vn
  Môi trường đã triển khai:
    VPS : Ubuntu 24.04 LTS (chạy Nginx, Frontend, Backend, PostgreSQL, Redis, MinIO)
    GPU : Linux AMD64, NVIDIA GPU (CUDA 12.x), kết nối VPS qua Tailscale VPN
  Tài khoản kiểm thử cho hội đồng: gửi riêng qua kênh bàn giao bảo mật,
  không ghi trong file này.

MỤC LỤC
  1. Thông tin dự án và chức năng
  2. Kiến trúc và hai cấu hình chạy (DEV / GPU)
  3. Cấu trúc thư mục
  4. Yêu cầu hệ thống
  5. Lấy mã nguồn và chuẩn bị model AI
  6. Cấu hình biến môi trường
  7. Triển khai VPS
  8. Triển khai GPU Server
  9. Kết nối VPS với GPU Server (bật AI)
  10. Chạy local (phát triển / debug)
  11. Sử dụng, kiểm thử và kiểm tra nghiệm thu
  12. Xử lý sự cố thường gặp
  13. Lưu ý bàn giao và bảo mật

======================================================================
1. THÔNG TIN DỰ ÁN VÀ CHỨC NĂNG
======================================================================

SmartRec là nền tảng AI đa phương thức hỗ trợ xử lý hậu kỳ các cuộc họp
được ghi âm hoặc ghi hình, chuyển dữ liệu audio/video phi cấu trúc thành
dữ liệu có cấu trúc để tra cứu, rà soát và lập biên bản.

Các chức năng chính:
  - Đăng ký, đăng nhập, phân quyền bằng JWT (hỗ trợ Google Sign-In).
  - Quản lý cuộc họp, thư mục; tải lên file đơn (< 2 GB) và tải lên
    phân mảnh (Chunked Upload, 2 GB - 5 GB, thời lượng tối đa 4 giờ).
  - Điều phối xử lý AI bất đồng bộ qua Redis/Celery, cập nhật tiến độ
    thời gian thực (WebSocket / STOMP), cơ chế Retry/Heartbeat.
  - Pipeline AI đa phương thức:
      + FFmpeg: tách audio, chuẩn hóa 16 kHz mono, cắt đoạn.
      + WebRTC: khử ồn và xử lý vọng âm.
      + pyannote-audio: phân tách và gán nhãn người nói (Diarization).
      + STT: nhận dạng giọng nói tiếng Việt, có code-switching
        (faster-whisper trên GPU hoặc whisper.cpp trên DEV, xem mục 2).
      + OpenCV + PaddleOCR: trích keyframe và đọc chữ trên slide.
      + Local LLM (Ollama, Qwen 2.5 7B Instruct Q4_K_M): tóm tắt, điểm
        chính, quyết định, danh sách công việc.
      + Google Gemini: fallback có kiểm soát, MẶC ĐỊNH TẮT.
  - Interactive Workspace: video đồng bộ transcript, quản lý Speaker,
    tìm kiếm/lọc, chỉnh sửa nội dung, xem slide và OCR.
  - Review-Save (Human-in-the-loop): lưu bản đã duyệt kèm mã băm SHA-256
    và nhật ký kiểm toán (Audit Log).
  - Xem trước và xuất DOCX (biên bản chuẩn hành chính Việt Nam), PDF,
    CSV, JSON; hỗ trợ tải lên và ánh xạ biểu mẫu DOCX cá nhân.
  - Chia sẻ bằng liên kết (có thể đặt passcode), Thùng rác có khôi phục.

======================================================================
2. KIẾN TRÚC VÀ HAI CẤU HÌNH CHẠY (DEV / GPU)
======================================================================

Kiến trúc Hybrid Event-Driven: VPS chạy web/backend/dữ liệu, GPU Server
chạy suy luận AI; hai máy nối qua mạng riêng (VPN / Tailscale).

  Trình duyệt
    -> [VPS] Nginx (80/443, TLS - https://smartrec.ap.vn)
       -> Frontend: React 18, Vite 5, TailwindCSS
       -> Core Backend: Java 17, Spring Boot 3.1.5 (cổng 8082, /api/v1)
          -> PostgreSQL 15 | Redis 7 (hàng đợi Celery) | MinIO (media)
    <--> (VPN / Tailscale) <-->
    -> [GPU Server] FastAPI AI Engine (cổng 8000, GET /health)
                    Celery Worker (đọc hàng đợi Redis của VPS, tải media
                    từ MinIO, chạy pipeline AI, callback về Backend)
                    Ollama (cổng 11434, model qwen2.5:7b-instruct-q4_K_M)

Các giai đoạn xử lý được lưu trong hệ thống: FFMPEG -> WEBRTC ->
PYANNOTE -> OUTPUT. Giai đoạn OUTPUT gồm STT, OCR keyframe (với video)
và làm giàu bằng LLM; trạng thái LLM được theo dõi riêng với trạng thái
hoàn thành lõi của job.

Hai cấu hình chạy (cùng công cụ, khác kích thước model và thiết bị):

  Thành phần  | Profile DEV (máy cá nhân, CPU/Apple) | Profile GPU (vận hành)
  ------------+----------------------------------------+-----------------------
  STT         | whisper.cpp, large-v3-turbo Q5_0       | faster-whisper
              | (Metal hoặc CPU); dự phòng             | large-v3, float16,
              | faster-whisper CPU int8                | CUDA
  Diarization | pyannote 3.1, DIARIZATION_DEVICE=auto  | pyannote 3.1,
              | (cpu/mps)                              | device=cuda
  OCR         | PaddleOCR PP-OCRv6 medium, CPU         | PaddleOCR PP-OCRv6
              |                                        | medium (CPU runtime)
  LLM         | Ollama Qwen2.5 7B Q4_K_M               | Ollama Qwen2.5 7B
              |                                        | Q4_K_M (CUDA)
  Khử ồn      | WebRTC + FFmpeg                        | WebRTC + FFmpeg

Ghi chú về OCR:
  - Phiên bản thư viện hiện ghim paddlepaddle==3.2.0 (bản CPU) và
    OCR_DEVICE=cpu để tương thích ổn định với các gói CUDA của torch và
    ctranslate2 trong cùng môi trường Python. OCR vẫn chạy tốt vì chỉ xử
    lý các ảnh keyframe đã lọc từ video. Nếu mở rộng sau này, có thể tách
    riêng môi trường hoặc chuyển sang paddlepaddle-gpu tương thích CUDA.

Ghi chú về hai profile:
  - Trong giai đoạn phát triển trên máy cá nhân, nhóm dùng profile DEV
    (model nhẹ hơn / lượng tử hóa mạnh hơn). Khi triển khai vận hành 2
    server (VPS + GPU Server), hệ thống dùng profile GPU đúng với kiến
    trúc thiết kế ban đầu.
  - Mọi số liệu benchmark (WER, DER, OCR, thời gian xử lý) phải ghi rõ
    profile, model và phần cứng đã chạy.

Công nghệ và phiên bản chính:
  - Frontend: React 18, Vite 5, Node.js 22 (build), Nginx 1.30.9.
  - Backend: Java 17, Spring Boot 3.1.5, Maven Wrapper 3.9.9, Spring
    Security/JWT, Spring Data JPA, WebSocket, Actuator.
  - AI Engine: Python 3.11, FastAPI, Celery, faster-whisper 1.1.1,
    ctranslate2 4.8.3, pyannote.audio 4.0.7 (pipeline
    pyannote/speaker-diarization-3.1), PaddlePaddle 3.2.0, PaddleOCR
    3.7.0, OpenCV 4.10.0.84, scikit-image 0.24.0, FFmpeg, Ollama.
  - Hạ tầng VPS: PostgreSQL 15.20, Redis 7.4.12, MinIO
    (ghcr.io/coollabsio/minio:RELEASE.2025-04-22T22-12-26Z), Certbot
    v5.11.0, Nginx 1.30.9.
  - Đóng gói: Docker, Docker Compose, GitHub Actions CI/CD.

======================================================================
3. CẤU TRÚC THƯ MỤC CHÍNH
======================================================================

  src/main/java/                   Backend Spring Boot.
  src/main/resources/              application.yml, template DOCX.
  src/main/resources/db/migration/ SQL migration của Backend.
  src/test/                        Test Backend.
  Frontend/smartrec-frontend/      React/Vite và test Frontend.
  ai-engine/app/                   FastAPI, Celery Worker, pipeline AI.
  ai-engine/tests/                 Test Python của AI Engine.
  models/                          Thư mục đặt model AI tải về ở gốc
                                   repository (KHÔNG commit lên Git).
  migrations/                      SQL migration cấp repository.
  deploy/vps/                      Docker Compose VPS, Nginx, bootstrap DB.
  deploy/gpu/                      Mẫu biến môi trường GPU.
  docs/                            Tài liệu kỹ thuật, kiểm thử và bàn giao.
  docker-compose.yml               Docker cho môi trường phát triển.
  docker-compose.gpu.yml           Override chạy AI Worker với NVIDIA GPU.
  pom.xml                          Maven, Java 17.

======================================================================
4. YÊU CẦU HỆ THỐNG
======================================================================

4.1. VPS (Web, Backend, Database, Cache, Storage)
  - Ubuntu 24.04 LTS; khuyến nghị 4 vCPU, 8 GB RAM, 40 GB SSD trở lên.
  - Docker Engine, Docker Compose plugin, Certbot (qua compose).
  - DNS: smartrec.ap.vn và storage.smartrec.ap.vn trỏ về VPS (khi triển
    khai trên domain mới, thay bằng domain tương ứng).
  - Mở TCP 80, 443 (public). Cổng Redis 6379 và MinIO 9000 CHỈ mở trên
    giao diện VPN. Cài và nối Tailscale (hoặc VPN tương đương).

4.2. GPU Server
  - Linux AMD64; GPU NVIDIA hỗ trợ CUDA 12.x, driver NVIDIA phù hợp,
    NVIDIA Container Toolkit (nếu chạy bằng Docker).
  - VRAM: khuyến nghị tối thiểu 12 GB - 16 GB để chạy đồng thời Whisper
    large-v3 (float16), pyannote 3.1 và Qwen2.5 7B Q4_K_M.
  - Phần mềm: Python 3.11, FFmpeg/FFprobe, Ollama, Tailscale, git.
  - Tài khoản Hugging Face và HF_TOKEN (xem mục 5.3).

4.3. Máy phát triển
  - Java 17, Maven Wrapper (./mvnw), Node.js 22 + npm, Docker.
  - Python 3.11 nếu chạy AI Engine native; Ollama; FFmpeg.
  - Với profile DEV trên Mac: whisper.cpp (lệnh whisper-cli) và chip
    Apple Silicon (Metal) hoặc CPU thường.

======================================================================
5. LẤY MÃ NGUỒN VÀ CHUẨN BỊ MODEL AI
======================================================================

5.1. Lấy mã nguồn
    git clone https://github.com/vnquyn5/SmartRec.git smartrec
    cd smartrec
    git checkout dev

5.2. Thư mục model (dùng đường dẫn tương đối theo ai-engine/.env.example)
  Từ thư mục gốc repository:
    mkdir -p models/whisper models/ocr
  Các lệnh chạy AI Engine sử dụng working directory là ai-engine/, nên
  "../models/..." trỏ tới thư mục models/ ở gốc repository.

  a) STT (profile DEV): cần lệnh whisper-cli và file model
     ggml-large-v3-turbo-q5_0.bin trong models/whisper/.
       macOS : brew install whisper-cpp
       Linux : git clone https://github.com/ggml-org/whisper.cpp
               rồi build theo hướng dẫn của whisper.cpp
     Tải model bằng script download-ggml-model.sh của whisper.cpp
     (chọn large-v3-turbo-q5_0), sau đó đặt file .bin vào models/whisper/.
  b) STT (profile GPU): faster-whisper tự tải model từ Hugging Face
     lần chạy đầu (cần Internet, cache lưu tại HF_HOME). Nên chạy thử
     một file ngắn trước khi demo để tải sẵn model.
  c) OCR: tải model PaddleOCR PP-OCRv6 medium (detection và recognition)
     về đúng hai thư mục sau:
       models/ocr/PP-OCRv6_medium_det
       models/ocr/PP-OCRv6_medium_rec
     Hệ thống KHÔNG tải model OCR lúc chạy; thiếu thư mục này thì job
     video sẽ lỗi. Khởi tạo một lần bằng PaddleOCR (cần Internet) để
     tải về thư mục cache ~/.paddlex/official_models/, sau đó sao chép
     hai thư mục det và rec tương ứng vào models/ocr/.
  d) LLM: trên máy chạy AI (mục 8 hoặc 10):
       ollama pull qwen2.5:7b-instruct-q4_K_M
       ollama list

5.3. Hugging Face (pyannote)
  - Tạo token đọc tại huggingface.co và đặt vào HF_TOKEN.
  - Đăng nhập tài khoản đó, mở trang model pyannote/speaker-diarization-3.1
    và model phụ thuộc pyannote/segmentation-3.0, bấm đồng ý điều khoản
    sử dụng (nếu log lần tải đầu báo thêm repo gated khác thì chấp thuận
    tương ứng). Nếu chưa đồng ý, tải model sẽ lỗi 401/403.

======================================================================
6. CẤU HÌNH BIẾN MÔI TRƯỜNG
======================================================================

Sao chép từ các file *.env.example, thay MỌI giá trị placeholder bằng bí
mật riêng, đặt quyền chmod 600. TUYỆT ĐỐI không ghi mật khẩu thật vào
file README hoặc commit file .env lên Git.

6.1. VPS  (deploy/vps/.env hoặc /etc/smartrec/staging.env)

  Tên miền và mạng:
    PUBLIC_DOMAIN=smartrec.ap.vn
    CERTBOT_EMAIL=<OPS_EMAIL>
    PRIVATE_BIND_ADDRESS=<VPS_VPN_IP>
    SMARTREC_FRESH_DB_CONFIRMATION=
      (để trống; chỉ điền ở bước khởi tạo DB lần đầu, mục 7)

  Database, Redis, MinIO:
    POSTGRES_DB=smartrec_db
    POSTGRES_USER=smartrec
    POSTGRES_PASSWORD=<DB_PASSWORD>
    REDIS_PASSWORD=<REDIS_PASSWORD>
    MINIO_ROOT_USER=<MINIO_ROOT_USER>
    MINIO_ROOT_PASSWORD=<MINIO_ROOT_SECRET>
    MINIO_APP_ACCESS_KEY=<MINIO_BACKEND_ACCESS_KEY>
    MINIO_APP_SECRET_KEY=<MINIO_BACKEND_SECRET>
    MINIO_BUCKET=smartrec-media
    MINIO_SLIDE_BUCKET=smartrec-slides

  Bảo mật (mỗi giá trị là một chuỗi ngẫu nhiên riêng, không dùng chung):
    JWT_SECRET=<base64url 32 byte>
    FILE_ACCESS_TOKEN_SECRET=<chuỗi ngẫu nhiên>
    SMARTREC_INTERNAL_TOKEN=<chuỗi ngẫu nhiên>
  Gợi ý sinh bí mật:  openssl rand -base64 32

  Image Docker (đã ghim sẵn trong file mẫu, giữ nguyên nếu không cần đổi):
    POSTGRES_IMAGE, REDIS_IMAGE, MINIO_IMAGE, MINIO_MC_IMAGE,
    CERTBOT_IMAGE, NGINX_IMAGE

  AI và giới hạn tốc độ (cấu hình vận hành 2 server):
    SMARTREC_LLM_ENABLED=true
    AI_ENGINE_BASE_URL=http://<GPU_VPN_IP>:8000
    RATE_LIMIT_GENERAL_PER_MINUTE=300
    RATE_LIMIT_CORS_PREFLIGHT_PER_MINUTE=120
    RATE_LIMIT_UPLOAD_PER_MINUTE=600
    RATE_LIMIT_WORKER_PER_MINUTE=300
  (Lưu ý: mặc định trong application.yml là 25 request/phút, quá thấp
  cho giao diện có polling và dễ gây lỗi 429; luôn đặt 300 khi vận hành.)

  Tích hợp tùy chọn:
    GOOGLE_CLIENT_ID=<GOOGLE_CLIENT_ID>
    GEMINI_FALLBACK_ENABLED=false
    GEMINI_DATA_SHARING_APPROVED=false
    GEMINI_API_KEY=<GEMINI_API_KEY>
  Gemini mặc định tắt. Chỉ bật khi tổ chức đồng ý chia sẻ dữ liệu ra
  ngoài; nội dung cuộc họp có thể là dữ liệu mật.

  Lưu ý:
    - SMARTREC_INTERNAL_TOKEN phải GIỐNG HỆT ở Backend (VPS), FastAPI
      và Celery Worker (GPU Server).
    - Không đưa secret Backend/MinIO/Redis vào biến VITE_ của Frontend.
    - Tài khoản MinIO cho Worker: tạo riêng user/access key có quyền
      đọc/ghi bucket smartrec-media (và smartrec-slides nếu xuất keyframe)
      hoặc cấp key tương ứng từ MinIO Console nội bộ.

6.2. GPU Server  (ai-engine/.env, sao chép từ ai-engine/.env.example)

  Kết nối về VPS qua VPN:
    REDIS_HOST=<VPS_VPN_IP>
    REDIS_PORT=6379
    CELERY_BROKER_URL=redis://:<REDIS_PASSWORD>@<VPS_VPN_IP>:6379/0
    CELERY_RESULT_BACKEND=redis://:<REDIS_PASSWORD>@<VPS_VPN_IP>:6379/1
    MINIO_ENDPOINT=http://<VPS_VPN_IP>:9000
    MINIO_ACCESS_KEY=<MINIO_WORKER_ACCESS_KEY>
    MINIO_SECRET_KEY=<MINIO_WORKER_SECRET>
    MINIO_BUCKET=smartrec-media
    MINIO_SLIDE_BUCKET=smartrec-slides
    BACKEND_BASE_URL=https://smartrec.ap.vn/api/v1
    SMARTREC_INTERNAL_TOKEN=<SMARTREC_INTERNAL_TOKEN>
    SMARTREC_LLM_ENABLED=true

  AI trên GPU (profile GPU):
    STT_BACKEND=faster-whisper
    STT_MODEL_ID=faster-whisper-large-v3
    WHISPER_DEVICE=cuda
    WHISPER_COMPUTE_TYPE=float16
    PYANNOTE_MODEL_ID=pyannote/speaker-diarization-3.1
    DIARIZATION_DEVICE=cuda
    HF_TOKEN=<HUGGINGFACE_TOKEN>
    OCR_DEVICE=cpu
    OCR_RECOGNITION_MODEL_DIR=../models/ocr/PP-OCRv6_medium_rec
    OCR_DETECTION_MODEL_DIR=../models/ocr/PP-OCRv6_medium_det
    LOCAL_LLM_ENDPOINT=http://127.0.0.1:11434/api/generate
    LOCAL_LLM_MODEL=qwen2.5:7b-instruct-q4_K_M
    SMARTREC_WORKSPACE_ROOT=/tmp/smartrec_workspace
    HF_HOME=/absolute/path/to/huggingface
    HF_HUB_CACHE=/absolute/path/to/huggingface/hub
    PYANNOTE_CACHE=/absolute/path/to/huggingface/hub
    CELERY_WORKER_CONCURRENCY=1
    SMARTREC_HEARTBEAT_INTERVAL_SECONDS=12
  Tùy chọn diarization (mặc định):
    PYANNOTE_TIMELINE_MODE=raw
    PYANNOTE_NUM_SPEAKERS / PYANNOTE_MIN_SPEAKERS / PYANNOTE_MAX_SPEAKERS
      (bỏ trống để tự động)
  (Biến CHROMA_HOST/CHROMA_PORT trong file mẫu chỉ dùng cho thử nghiệm
  mở rộng cục bộ, không thuộc pipeline vận hành VPS + GPU.)

6.3. Máy phát triển (profile DEV, ai-engine/.env)
  Giữ giá trị mặc định của ai-engine/.env.example (localhost), và:
    STT_BACKEND=whisper.cpp
    STT_MODEL_ID=whisper.cpp-large-v3-turbo-q5_0
    WHISPER_MODEL_PATH=../models/whisper/ggml-large-v3-turbo-q5_0.bin
    WHISPER_CPP_BIN=whisper-cli
    WHISPER_CPP_DEVICE=auto
    WHISPER_CPP_THREADS=4
    WHISPER_CPP_TIMEOUT_SECONDS=1800
    WHISPER_CPP_CPU_FALLBACK=true
    WHISPER_DEVICE=cpu
    WHISPER_COMPUTE_TYPE=int8
    DIARIZATION_DEVICE=auto
    OCR_DEVICE=cpu
  Điền HF_TOKEN, MINIO_ACCESS_KEY/SECRET_KEY, SMARTREC_INTERNAL_TOKEN
  (giống file .env gốc của Backend).

6.4. Frontend  (Frontend/smartrec-frontend/.env)
    VITE_APP_ENV=production
    VITE_API_BASE_URL=https://smartrec.ap.vn/api/v1
    VITE_WS_URL=
    VITE_API_TIMEOUT_MS=50000
    VITE_GOOGLE_CLIENT_ID=<GOOGLE_CLIENT_ID>
    VITE_ENABLE_DEBUG_EVENTS=false

======================================================================
7. TRIỂN KHAI VPS
======================================================================

Mọi lệnh docker compose ở mục này chạy trong thư mục deploy/vps/.

  Bước 1: Chuẩn bị môi trường
        cd deploy/vps
        cp .env.example .env
        chmod 600 .env
        nano .env
        docker compose pull

  Bước 2: Cấp chứng chỉ TLS (lần đầu)
        docker compose --profile ops up -d acme-bootstrap
        docker compose --profile ops run --rm certbot-issue
        docker compose --profile ops stop acme-bootstrap
    Bật gia hạn tự động (sao chép file .service/.timer từ deploy/vps/
    vào /etc/systemd/system/ nếu chưa cài):
        sudo systemctl daemon-reload
        sudo systemctl enable --now smartrec-certbot-renew.timer
        systemctl list-timers | grep smartrec

  Bước 3: Khởi tạo database (CHỈ cho database mới và rỗng)
    - Đặt trong .env:
        SMARTREC_FRESH_DB_CONFIRMATION=I_UNDERSTAND_THIS_DATABASE_MUST_BE_EMPTY
    - Chạy:
        docker compose run --rm database-bootstrap
    - Sau khi thành công, XÓA giá trị biến này (để trống).

  Bước 4: Khởi động dịch vụ
        docker compose up -d --build
    (Bucket MinIO smartrec-media và smartrec-slides được khởi tạo tự
    động bởi service khởi tạo MinIO trong gói compose.)

  Bước 5: Kiểm tra
        docker compose ps
        curl -fsS https://smartrec.ap.vn/healthz
        curl -fsS https://smartrec.ap.vn/api/v1/actuator/health/liveness
        curl -fsS https://smartrec.ap.vn/api/v1/actuator/health/readiness
        curl -fsS https://storage.smartrec.ap.vn/minio/health/live
    Tất cả phải trả về HTTP 200.

  Tạo tài khoản quản trị (Administrator):
    Người dùng thường đăng ký trực tiếp trên giao diện. Để cấp quyền
    quản trị (ADMIN), cập nhật vai trò trực tiếp trong bảng tài khoản
    PostgreSQL qua psql nội bộ trên VPS (gửi thông tin đăng nhập cho
    người vận hành qua kênh riêng, không lưu trong mã nguồn).

  Khởi động lại một service mà không ảnh hưởng dữ liệu volume:
        docker compose up -d --no-deps --force-recreate backend
        docker compose restart frontend

======================================================================
8. TRIỂN KHAI GPU SERVER
======================================================================

8.1. Cài phần mềm nền (Ubuntu)
        sudo apt update
        sudo apt install -y ffmpeg git libgl1 libglib2.0-0 \
                            software-properties-common
        sudo add-apt-repository -y ppa:deadsnakes/ppa
        sudo apt update
        sudo apt install -y python3.11 python3.11-venv
        nvidia-smi
        curl -fsSL https://ollama.com/install.sh | sh
        ollama pull qwen2.5:7b-instruct-q4_K_M
        curl -fsSL https://tailscale.com/install.sh | sh
        sudo tailscale up
        tailscale ip -4
    libgl1 và libglib2.0-0 cần cho opencv-contrib-python trên máy chủ
    không có giao diện đồ họa.
    ctranslate2 4.8.3 và torch yêu cầu thư viện CUDA 12.x / cuDNN 9.

8.2. Cài AI Engine
        cd ai-engine
        cp .env.example .env
        python3.11 -m venv .venv
        source .venv/bin/activate
        python -m pip install --upgrade pip
        python -m pip install -r requirements.txt -r requirements_ai.txt
        python -m pip install paddlepaddle==3.2.0 paddleocr==3.7.0 \
            opencv-contrib-python==4.10.0.84 scikit-image==0.24.0

    Xử lý xung đột OpenCV (bắt buộc sau khi cài nếu tồn tại cả hai gói):
        pip list | grep -i opencv
    Nếu thấy cả opencv-python-headless và opencv-contrib-python, chạy:
        python -m pip uninstall -y opencv-python-headless opencv-contrib-python
        python -m pip install opencv-contrib-python==4.10.0.84
        python -c "import cv2; print(cv2.__version__)"
        python -m pip check
    Nên lưu bản khóa môi trường đã chạy ổn định:
        pip freeze > requirements.lock.txt
    Chuẩn bị models/ theo mục 5.2, cập nhật ai-engine/.env theo mục 6.2.

8.3. Chạy thử trực tiếp (hai terminal riêng với venv đã kích hoạt)
    python -m uvicorn app.main:app --host <GPU_VPN_IP> --port 8000
    python -m celery -A app.celery_app:celery_app worker \
           --loglevel=INFO --pool=solo --concurrency=1
  Chỉ chạy MỘT worker cho mỗi hàng đợi để tránh xử lý trùng.
  Dùng --host <GPU_VPN_IP> để cổng 8000 chỉ lắng nghe trong mạng VPN.

8.4. Chạy nền bằng systemd (khuyến nghị)
  /etc/systemd/system/smartrec-ai-api.service
    [Unit]
    Description=SmartRec AI Engine API
    After=network-online.target tailscaled.service
    [Service]
    User=<APP_USER>
    WorkingDirectory=/opt/smartrec/ai-engine
    EnvironmentFile=/opt/smartrec/ai-engine/.env
    ExecStart=/opt/smartrec/ai-engine/.venv/bin/python -m uvicorn \
      app.main:app --host <GPU_VPN_IP> --port 8000
    Restart=on-failure
    [Install]
    WantedBy=multi-user.target

  /etc/systemd/system/smartrec-ai-worker.service
    [Unit]
    Description=SmartRec AI Celery Worker
    After=network-online.target tailscaled.service
    [Service]
    User=<APP_USER>
    WorkingDirectory=/opt/smartrec/ai-engine
    EnvironmentFile=/opt/smartrec/ai-engine/.env
    ExecStart=/opt/smartrec/ai-engine/.venv/bin/python -m celery \
      -A app.celery_app:celery_app worker --loglevel=INFO \
      --pool=solo --concurrency=1
    Restart=on-failure
    [Install]
    WantedBy=multi-user.target

    sudo systemctl daemon-reload
    sudo systemctl enable --now smartrec-ai-api smartrec-ai-worker
    journalctl -u smartrec-ai-worker -f

8.5. Chạy bằng Docker (tùy chọn khi có NVIDIA Container Toolkit)
    docker compose -f docker-compose.yml -f docker-compose.gpu.yml \
        up -d --build

======================================================================
9. KẾT NỐI VPS VỚI GPU SERVER (BẬT AI)
======================================================================

  Bước 1: Trên VPS, kiểm tra biến môi trường trong deploy/vps/.env
          (hoặc /etc/smartrec/staging.env):
        PRIVATE_BIND_ADDRESS=<VPS_VPN_IP>
        SMARTREC_LLM_ENABLED=true
        AI_ENGINE_BASE_URL=http://<GPU_VPN_IP>:8000
        RATE_LIMIT_GENERAL_PER_MINUTE=300
        RATE_LIMIT_CORS_PREFLIGHT_PER_MINUTE=120
  Bước 2: Áp dụng:
        cd deploy/vps
        docker compose up -d redis minio
        docker compose up -d --no-deps --force-recreate backend
  Bước 3: Kiểm tra từ VPS:
        curl -i --connect-timeout 5 http://<GPU_VPN_IP>:8000/health
      Mong đợi: HTTP 200 {"status":"HEALTHY","service":"smartrec-ai-engine"}
  Bước 4: Kiểm tra Worker đã kết nối Redis (trên VPS):
        docker compose exec redis sh -c \
          'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli INFO clients'
      Mong đợi: blocked_clients >= 1.
  Bước 5: Từ GPU Server kiểm tra MinIO:
        curl -fsS http://<VPS_VPN_IP>:9000/minio/health/live
  Bước 6: Chạy kiểm tra nghiệm thu ở mục 11.3.

======================================================================
10. CHẠY LOCAL (PHÁT TRIỂN / DEBUG)
======================================================================

  1. Tạo file môi trường:
       cp -n .env.example .env
       cp -n Frontend/smartrec-frontend/.env.example \
             Frontend/smartrec-frontend/.env
       cp -n ai-engine/.env.example ai-engine/.env
     Điền giá trị theo mục 6.3.
  2. Hạ tầng (PostgreSQL, Redis, MinIO) bằng Docker:
       docker compose up -d postgres redis minio minio-init
  3. Backend (http://localhost:8082/api/v1):
       set -a; source .env; set +a
       ./mvnw spring-boot:run
     (Lưu ý: application.yml hỗ trợ đọc biến môi trường từ shell hoặc
     file .env ở gốc repository.)
  4. Frontend (http://localhost:5173):
       cd Frontend/smartrec-frontend
       npm ci
       npm run dev
  5. AI Engine (khi muốn chạy pipeline thật trên máy cá nhân):
       cd ai-engine
       source .venv/bin/activate
       python -m uvicorn app.main:app --host 127.0.0.1 --port 8000
       python -m celery -A app.celery_app:celery_app worker \
              --loglevel=INFO --pool=solo --concurrency=1
     Cần Ollama đang chạy, models/ đã tải (mục 5.2), và
     SMARTREC_INTERNAL_TOKEN trùng với .env gốc.

  Khi chỉ phát triển giao diện hoặc Review-Save, Audit Log, Export, Trash,
  có thể dùng dữ liệu đã lưu trong PostgreSQL mà không cần chạy AI.

======================================================================
11. SỬ DỤNG, KIỂM THỬ VÀ KIỂM TRA NGHIỆM THU
======================================================================

11.1. Luồng sử dụng tiêu chuẩn
  1. Truy cập https://smartrec.ap.vn, đăng ký hoặc đăng nhập.
  2. Tải lên file audio/video (< 2 GB: tải đơn; 2 - 5 GB: chunked;
     thời lượng tối đa 4 giờ).
  3. Theo dõi tiến độ: FFMPEG -> WEBRTC -> PYANNOTE -> OUTPUT (STT, OCR
     keyframe, tóm tắt và công việc do LLM).
  4. Mở Interactive Workspace: phát video đồng bộ transcript, đổi tên
     hoặc gộp Speaker, xem tóm tắt, công việc, slide và văn bản OCR.
  5. Sửa Summary, Action Items, Transcript và bấm "Lưu review"
     (Review-Save) để ghi nhận bản đã duyệt kèm Audit Log.
  6. Mở Xuất dữ liệu (Export):
       - Có thể sửa trực tiếp trên Live Preview rồi Review-Save lại.
       - Xuất DOCX (biên bản chuẩn hành chính), PDF (A4), CSV (UTF-8
         BOM) hoặc JSON.
       - Hoặc dùng tab "Biểu mẫu cá nhân (DOCX)" để tải lên mẫu riêng
         (tối đa 10 MB, không macro/liên kết ngoài), kiểm tra ánh xạ
         rồi xuất.
  7. Chia sẻ: tạo liên kết chỉ đọc, có thể đặt passcode; tắt liên kết
     khi không cần.
  8. Thùng rác: đưa vào thùng rác, khôi phục hoặc xóa vĩnh viễn (chủ
     sở hữu); tự xóa sau 30 ngày (TRASH_RETENTION_DAYS=30).
  9. Quản trị viên: màn hình AI Model Governance và AI Usage Reporting
     (thống kê gọi model local/Gemini, bật/tắt fallback, hạn mức).

11.2. Kiểm thử tự động
  Backend (thư mục gốc):
    ./mvnw -Dsmartrec.integration=false test
  Backend integration (CI, PostgreSQL service):
    ./mvnw -Dsmartrec.integration=true \
      -Dsmartrec.audit.test.ddl-auto=create-drop \
      -Dtest=MeetingAuditLogServiceIntegrationTest test
  Frontend:
    cd Frontend/smartrec-frontend
    npm test
    npm run build
  AI Engine:
    cd ai-engine
    python -m pytest tests -q

11.3. Kiểm tra nghiệm thu nhanh (smoke test, 10 - 15 phút)
  Chuẩn bị một video họp mẫu ngắn (2 - 3 phút, có slide, tối thiểu
  2 người nói, tiếng Việt xen thuật ngữ tiếng Anh):
    a. Đăng nhập, upload file mẫu.
    b. Job chuyển lần lượt các stage và kết thúc trạng thái hoàn thành.
    c. Workspace có transcript kèm nhãn Speaker, slide keyframe và văn
       bản OCR (với video), tóm tắt và danh sách công việc.
    d. Bấm một câu transcript: player nhảy đến đúng thời điểm.
    e. Sửa một công việc, Review-Save, xuất DOCX và PDF; mở file kiểm
       tra tiếng Việt có dấu.
    f. Màn hình AI Usage (quản trị): có bản ghi lần gọi model.

======================================================================
12. XỬ LÝ SỰ CỐ THƯỜNG GẶP
======================================================================

1. Backend không gọi được GPU / SocketException / Connection refused
   - Kiểm tra AI_ENGINE_BASE_URL (IP VPN hiện tại của GPU Server).
   - curl http://<GPU_VPN_IP>:8000/health từ host VPS và từ trong
     container backend (docker compose exec backend curl ...).
   - Đảm bảo uvicorn trên GPU Server đang chạy và lắng nghe đúng IP VPN.

2. Job kẹt ở QUEUED (0%, FFMPEG)
   - Kiểm tra Celery Worker có đang chạy (lỗi phổ biến: chỉ bật API
     cổng 8000 mà quên Worker).
   - Kiểm tra Redis bind đúng địa chỉ VPN (PRIVATE_BIND_ADDRESS), mật
     khẩu Redis và blocked_clients trong redis-cli INFO clients.

3. "Storage download failed due to a network error"
   - GPU Server phải truy cập được MinIO qua MINIO_ENDPOINT; kiểm tra
     độ ổn định VPN khi tải file video lớn.

4. Xuất báo cáo báo MEETING_WORD_EXPORT_REVIEW_NOT_CONFIRMED
   - Cần bản Review-Save đã xác nhận (snapshot SHA-256). Bấm "Xác nhận
     Review-Save ngay và xuất lại" trong popup Export hoặc "Lưu review"
     ở tab AI Summary.

5. Tải lên biểu mẫu DOCX cá nhân bị từ chối (HTTP 400)
   - File phải là .docx hợp lệ, <= 10 MB, tối đa 100 trường; không có
     macro (.docm), mã nhúng hoặc liên kết ngoài (TargetMode="External").
   - Mẫu phải có placeholder {{...}}, dòng kẻ trống (___ hoặc ....),
     ô bảng trống sau nhãn, hoặc bảng công việc có cột công việc và
     người phụ trách.

6. Lỗi 429 TOO_MANY_REQUESTS
   - Vượt giới hạn RateLimitingFilter. Đặt
     RATE_LIMIT_GENERAL_PER_MINUTE=300 theo mục 9 rồi recreate backend.
     Đóng bớt tab trình duyệt đang polling song song.

7. Lỗi tải pyannote (401/403, "gated repo")
   - Kiểm tra HF_TOKEN còn hiệu lực và tài khoản đã đồng ý điều khoản
     của các model pyannote (mục 5.3). Kiểm tra HF_HOME có quyền ghi.

8. CUDA không dùng được / hết bộ nhớ GPU
   - Chạy nvidia-smi; kiểm tra driver, CUDA/cuDNN 12.x khớp torch và
     ctranslate2. Đặt CELERY_WORKER_CONCURRENCY=1 và chỉ chạy 1 worker.
   - Nếu thiếu VRAM: kiểm tra không có tiến trình khác chiếm GPU; có
     thể hạ WHISPER_COMPUTE_TYPE=int8_float16 hoặc đặt tạm
     DIARIZATION_DEVICE=cpu để giảm tải bộ nhớ.

9. Ollama không phản hồi hoặc job dừng ở bước tóm tắt
   - curl http://127.0.0.1:11434/api/tags trên máy chạy AI; kiểm tra
     model qwen2.5:7b-instruct-q4_K_M có trong danh sách.
   - Lỗi LLM không làm mất transcript và nhãn người nói đã lưu; trạng
     thái LLM theo dõi riêng, có thể chạy lại.

10. Job video lỗi ở OCR
    - Kiểm tra OCR_DETECTION_MODEL_DIR và OCR_RECOGNITION_MODEL_DIR trỏ
      đúng thư mục model (không tải model lúc chạy), và kiểm tra xung
      đột OpenCV (mục 8.2).

11. whisper-cli not found / không thấy model (profile DEV)
    - Kiểm tra WHISPER_CPP_BIN có trong PATH và WHISPER_MODEL_PATH tính
      từ thư mục ai-engine/ (nơi chạy Worker).

12. Giao diện báo mất kết nối realtime / 502 khi dùng WebSocket
    - Kiểm tra cấu hình Nginx cho WebSocket (Upgrade, Connection) và
      VITE_WS_URL; tải lại trang để lấy trạng thái từ REST snapshot.

13. Trình duyệt báo chứng chỉ hết hạn
    - Kiểm tra timer gia hạn smartrec-certbot-renew.timer và log
      certbot; DNS của storage.smartrec.ap.vn phải trỏ đúng VPS.

======================================================================
13. LƯU Ý BÀN GIAO VÀ BẢO MẬT
======================================================================

  - Đổi toàn bộ mật khẩu và bí mật (JWT_SECRET, FILE_ACCESS_TOKEN_SECRET,
    SMARTREC_INTERNAL_TOKEN, REDIS_PASSWORD, thông tin PostgreSQL và
    MinIO) trước khi triển khai môi trường chính thức mới.
  - Không đưa .env, API key (Gemini, Hugging Face), SSH key hoặc dữ liệu
    cuộc họp thật vào Git. Không dùng dữ liệu họp thật để demo nếu nội
    dung là thông tin mật.
  - Cổng Redis (6379), MinIO (9000) và AI Engine (8000) chỉ mở trong mạng
    VPN; chỉ cổng 80 và 443 mở ra Internet. Nên bật firewall (ufw) cho
    phép các cổng nội bộ chỉ từ giao diện VPN.
  - Gemini mặc định tắt (GEMINI_FALLBACK_ENABLED=false). Chỉ bật khi đã
    có chấp thuận chia sẻ dữ liệu (GEMINI_DATA_SHARING_APPROVED=true).
  - Không chạy docker compose down -v hoặc docker system prune --volumes
    trên VPS (mất dữ liệu PostgreSQL, Redis AOF và MinIO).
  - Sao lưu định kỳ: thực hiện pg_dump đối với cơ sở dữ liệu PostgreSQL
    và đồng bộ dữ liệu bucket MinIO (smartrec-media, smartrec-slides) ra
    vùng lưu trữ dự phòng.
  - Giới hạn nghiệp vụ MVP:
      + Tải đơn < 2 GB; chunked 2 - 5 GB; thời lượng tối đa 4 giờ.
      + Biểu mẫu DOCX cá nhân: tối đa 10 MB, 100 trường.
      + Thùng rác tự xóa sau 30 ngày.
      + AI chỉ tạo bản nháp; nội dung cần được người dùng rà soát và
        Review-Save trước khi xuất chính thức.
  - Báo cáo benchmark chi tiết (WER, DER, OCR, thời gian xử lý) được
    lưu kèm cấu hình phần cứng và profile trong thư mục docs/.
