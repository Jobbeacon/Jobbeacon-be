# Jobbeacon Backend

Backend service cho hệ thống Jobbeacon: thu thập, lưu trữ và phân loại tin tuyển dụng (job posting), xây dựng bằng Spring Boot 3 (Java 21) + PostgreSQL (pgvector) + RabbitMQ. Không xác thực Firebase token: gateway (`../Jobbeacon-gateway`) làm việc đó và chuyển danh tính qua header `X-User-*`.

## Yêu cầu môi trường

- Java 21
- Maven 3.9+
- PostgreSQL 16+ **có cài extension [pgvector](https://github.com/pgvector/pgvector)** (dùng image `pgvector/pgvector:pg16` nếu chạy Postgres bằng Docker — Postgres thường không có sẵn extension này)
- RabbitMQ
- Gemini API key (tuỳ chọn — chỉ cần nếu muốn bật tính năng tự động phân loại category cho job posting bằng embedding)

## Cấu hình (biến môi trường)

Toàn bộ cấu hình mặc định nằm ở [`src/main/resources/application.yml`](src/main/resources/application.yml), override qua biến môi trường:

| Biến môi trường | Mặc định | Ý nghĩa |
|---|---|---|
| `PROFILE_ACTIVE` | `local` | Spring profile |
| `DB_URL` | `jdbc:postgresql://localhost:5432/job_platform` | JDBC URL Postgres |
| `DB_USERNAME` | `postgres` | User DB |
| `DB_PASSWORD` | `postgres` | Password DB |
| `LIQUIBASE_ENABLED` | `true` | Bật/tắt chạy migration Liquibase khi start |
| `RABBITMQ_HOST` / `RABBITMQ_PORT` | `localhost` / `5672` | Kết nối RabbitMQ |
| `RABBITMQ_USERNAME` / `RABBITMQ_PASSWORD` | `guest` / `guest` | Auth RabbitMQ |
| `RABBITMQ_PREFETCH` | `5` | Số message RabbitMQ giao trước cho BE. Đặt quá cao thì message chờ lâu hơn 30 phút và RabbitMQ đóng channel |
| `CORS_ORIGINS` | `http://localhost:5173` | Origin được phép gọi API |
| `GEMINI_API_KEY` | *(rỗng)* | API key Gemini — cần để tính năng phân loại category tự động hoạt động |
| `GEMINI_EMBEDDING_MODEL` | `gemini-embedding-2` | Model embedding dùng để encode job posting |
| `GEMINI_CHAT_MODELS` | `gemini-3.5-flash-lite,gemini-3.1-flash-lite,gemma-4-26b-a4b-it,gemma-4-31b-it` | Model LLM, tốt nhất đứng trước. Lỗi hoặc hết quota thì xoay hết key rồi mới sang model sau |
| `GEMINI_TOTAL_TIMEOUT` | `90s` | Sau thời gian này, tác vụ nền không thử thêm model hay key nào |
| `GEMINI_REQUEST_TIMEOUT` | `30s` | Thời gian chờ tối đa của một request Gemini (chat và đọc CV có timeout riêng) |
| `GEMINI_EMBEDDING_DIMENSION` | `1536` | Số chiều embedding (phải khớp với embedding của category) |
| `CATEGORY_CLASSIFICATION_MIN_SCORE` | `0.72` | Ngưỡng điểm cosine similarity tối thiểu để chọn category |
| `CATEGORY_CLASSIFICATION_MIN_MARGIN` | `0.03` | Ngưỡng chênh lệch điểm tối thiểu giữa Top 1 và Top 2 |
| `SEMANTIC_MATCHING_ENABLED` | `true` | Embed CV/vị trí mong muốn và job ở nền để gợi ý việc làm theo nghĩa; tắt thì gợi ý chỉ dựa trên graph và từ trong chức danh |
| `SEMANTIC_MATCHING_INTERVAL` | `PT30S` | Thời gian nghỉ giữa hai lượt chạy nền |
| `SEMANTIC_MATCHING_BATCH_SIZE` | `50` | Số CV và số job embed mỗi lượt (mỗi loại) |
| `GEMINI_DAILY_QUOTA_COOLDOWN` | `10m` | Key hết quota theo ngày (429, quota `...PerDay...`) bị bỏ qua trong khoảng này |
| `JOB_POSTING_CONCURRENCY` | `1` | Số consumer của queue `job-posting.parsed`. Tăng lên thì xả backlog nhanh hơn, nhưng hai tin của một công ty mới có thể tạo công ty hai lần |
| `JOB_ENRICHMENT_ENABLED` | `true` | Job crawl được lưu ngay, không chờ Gemini; khi Gemini không dùng được (hết quota, quá tải) thì category và skill mới được điền bù ở nền (bảng `job_enrichment_pending`) |
| `JOB_ENRICHMENT_INTERVAL` | `PT1M` | Thời gian nghỉ giữa hai lượt điền bù |
| `JOB_ENRICHMENT_BATCH_SIZE` | `50` | Số job điền bù mỗi lượt; lượt dừng ngay khi Gemini lại không dùng được |
| `JOB_ENRICHMENT_MAX_ATTEMPTS` | `5` | Số lần lỗi (không tính hết quota) trước khi bỏ qua một job |
| `CHAT_DAILY_LIMIT` | `100` | Số tin nhắn chatbot mỗi user mỗi ngày (giờ Việt Nam), đếm trong Redis; vượt thì trả 429 `chat_daily_limit` trước khi gọi Gemini. `0` = không giới hạn |
| `CHAT_LOG_ENABLED` | `true` | Ghi mỗi lượt chatbot vào `chat_turn_log`/`chat_tool_call_log` để admin thống kê (`GET /api/v1/admin/chat-stats`). Chỉ lưu tool, tham số, outcome, model, token, độ trễ; không lưu nội dung tin nhắn |
| `CHAT_LOG_RETENTION` | `180d` | Log cũ hơn thời gian này bị xoá lúc 03:30 hằng đêm; `0d` để giữ mãi |
| `CHAT_LOG_MAX_PENDING` | `200` | Số bản ghi tối đa chờ ghi DB; vượt quá thì bỏ bớt, chat không bị chậm |
| `PORT` | `8080` | Cổng HTTP server |
| `EUREKA_URL` | `http://localhost:8761/eureka/` | Discovery server (`../Jobbeacon-discovery`); BE đăng ký với tên `jobbeacon-be`, recommendation gọi BE qua tên này |
| `EUREKA_ENABLED` | `true` | Tắt để chạy BE không cần discovery |

## Cài đặt & chạy

### 1. Chuẩn bị database

Tạo database Postgres (image có sẵn pgvector), ví dụ bằng Docker:

```bash
docker run -d --name jobbeacon-db \
  -e POSTGRES_DB=job_platform \
  -e POSTGRES_PASSWORD=postgres \
  -p 5432:5432 \
  pgvector/pgvector:pg16
```

Khi app start lần đầu, Liquibase sẽ tự chạy migration để tạo schema, bật extension `vector`, và seed sẵn cây category (chưa có embedding).

### 2. Tải file category embeddings (bắt buộc để phân loại category hoạt động)

Cây category đã được seed sẵn qua Liquibase, nhưng **vector embedding của từng category** không nằm trong git (file JSON ~50MB) — cần tải thủ công:

1. Tải file tại: **https://drive.google.com/file/d/1ZNWiMgbpShkZSqcinJ1LQwRWRtzsW3bv/view?usp=sharing**
2. Đặt file đã tải vào đúng đường dẫn sau, đổi tên thành `src/main/resources/db/changelog/data/category_embeddings.json` nếu cần:
   ```
   src/main/resources/data/category_embeddings.json
   ```

Khi app khởi động, [`CategoryEmbeddingInitializer`](src/main/java/com/jobbeacon/configuration/CategoryEmbeddingInitializer.java) sẽ tự đọc file này, match từng category theo cột `path`, và ghi embedding vào DB. Cơ chế này **idempotent** — nếu tất cả category đã có embedding thì sẽ tự bỏ qua ở các lần start sau, nên có thể xoá file JSON khỏi máy sau khi chạy thành công lần đầu.

> Nếu không cung cấp file này, app vẫn chạy bình thường nhưng tính năng tự động phân loại category cho job posting (`processJobPostingMessage`) sẽ không chọn được category nào do không có embedding để so sánh.

### 3. RabbitMQ

Chạy RabbitMQ (mặc định trỏ tới `localhost:5672`, user/pass `guest`/`guest`):

```bash
docker run -d --name jobbeacon-mq -p 5672:5672 -p 15672:15672 rabbitmq:3-management
```

### 4. Build & chạy

```bash
mvn clean package
java -jar target/jobbeacon-be.jar
```

Hoặc chạy trực tiếp khi dev:

```bash
mvn spring-boot:run
```

Hoặc build & chạy bằng Docker (xem [`Dockerfile`](Dockerfile)):

```bash
docker build -t jobbeacon-be .
docker run -p 8080:8080 --env-file .env jobbeacon-be
```

Mặc định app chạy ở `http://localhost:8080` với context path `/jobbeacon-be`: mọi endpoint có dạng `/jobbeacon-be/api/v1/...`, API docs (Swagger/OpenAPI) tại `/jobbeacon-be/swagger-ui.html`. Từ ngoài, gọi qua gateway với cùng đường dẫn (`http://localhost:8088/jobbeacon-be/...`); `/jobbeacon-be/internal/**` chỉ dành cho service nội bộ, gateway không chuyển tới.

## Tìm kiếm job

Danh sách job đọc Elasticsearch. Chi tiết job vẫn đọc Postgres. Phần đồng bộ index nằm ở service riêng [`../Jobbeacon-sync`](../Jobbeacon-sync).

Postgres dùng cho CDC là service `jobbeacon-db` trong `infras-deployment`, cổng host `5433`, `wal_level=logical`. Container Postgres khác đang chiếm cổng `5432` không dùng cho luồng này.

```bash
DB_URL=jdbc:postgresql://localhost:5433/job_platform \
ELASTICSEARCH_URL=http://localhost:9200 \
mvn spring-boot:run
```

`SEARCH_BACKFILL_ON_STARTUP=true` ghi một hàng outbox cho mỗi job hiện có. CDC kéo các hàng đó lên index `jobs`.

Khi đổi hình dạng document tìm kiếm (thêm hoặc đổi cách tính một trường), tăng `JobSearchDocuments.VERSION`. Lần khởi động sau, `JobSearchDocumentUpgrader` tự ghi lại outbox cho mọi job **một lần** rồi lưu phiên bản vào bảng `search_document_state`, không cần đặt biến nào. Nó chỉ chạy khi index đã map các trường trong `JobSearchDocuments.REQUIRED_MAPPED_FIELDS`, nên phải deploy `Jobbeacon-sync` (mapping mới) **trước** BE; nếu chưa, BE ghi cảnh báo và thử lại ở lần khởi động sau. Tắt bằng `app.search.document-upgrade-on-startup=false`.

### Bản đồ

Mỗi document có `places` (nested): một ghim cho mỗi phường/xã của job, hoặc tâm tỉnh khi tin chỉ ghi tỉnh. Toạ độ là **tâm phường/xã** lấy từ `address/vn-admin-2025.json` (vietnamadminunits, MIT, đủ 3 321 phường); tâm tỉnh là phường trung tâm hành chính (`AdminUnitCoordinates`). Không geocode từng địa chỉ.

- `GET /api/v1/jobs` nhận thêm `bbox=minLon,minLat,maxLon,maxLat` (khung bản đồ) và `place=w:<mã phường>|p:<mã tỉnh>`; mỗi job trả `place_keys`.
- `GET /api/v1/jobs/map` nhận mọi bộ lọc của `/jobs` (+ `bbox`), trả `points[{key, lat, lon, precision, label, job_count}]`, `total_in_view`, `without_location`.
- `GET /api/v1/jobs/{id}` trả thêm `places[{key, ward_name, province_name, lat, lon, precision}]` (đọc Postgres).

## Đánh giá chatbot (JobBeacon Agent)

Hai lớp kiểm tra:

- **Harness offline** (`ChatbotServiceImplTest`, chạy trong `mvn test`): Gemini được giả lập theo từng vòng, kiểm tra vòng lặp agent (số vòng tool, thử lại, grounding link, giới hạn lượt, ghi log, thẻ job). Không tốn quota.
- **Eval online** (`ChatAgentEval`, **không** chạy trong `mvn test` vì tốn quota): 20 kịch bản gửi tới Gemini thật với prompt và khai báo tool thật (enum tỉnh/thành, ngành đọc từ seed Liquibase); tool trả dữ liệu cố định (`ChatEvalFixtures`, có một tin chèn prompt injection). Mỗi kịch bản có tiêu chí chấm trong `ChatEvalScenarios` (đúng tool, đúng tham số, không bịa link, không bị injection, đúng ngôn ngữ...). Mỗi lần chạy tốn khoảng 30-70 request.

```bash
GEMINI_API_KEY=... CHAT_EVAL_MODEL=gemini-3.5-flash-lite mvn test -Dtest=ChatAgentEval
```

| Biến | Mặc định | Ý nghĩa |
|---|---|---|
| `CHAT_EVAL_MODEL` | `gemini-3.5-flash-lite` | Model chạy eval (một model, không xoay vòng) |
| `CHAT_EVAL_ONLY` | *(rỗng)* | Chỉ chạy các kịch bản này, ví dụ `s01-salary,s19-injection` |
| `CHAT_EVAL_MIN_PASS` | `0.7` | Tỉ lệ kịch bản đạt tối thiểu, thấp hơn thì test fail |
| `CHAT_EVAL_PAUSE_MS` | `3000` | Nghỉ giữa các kịch bản để tránh 429 |

Báo cáo Markdown (tổng hợp, theo nhóm, từng kịch bản, toàn bộ hội thoại) ghi ra `target/chat-eval/<model>-<thời điểm>.md`. Model không cho kết quả giống nhau mỗi lần, nên khi so sánh trước/sau một thay đổi hãy chạy vài lần và lấy trung bình.
