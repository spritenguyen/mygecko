# NDB Browser — Trình duyệt Android GeckoView + uBlock Origin

**NDB Browser** là trình duyệt Android mã nguồn mở siêu nhẹ, không telemetry, dùng nhân **Mozilla GeckoView**, tích hợp sẵn **uBlock Origin** (tự cập nhật từ Mozilla AMO) và giao diện **Material 3 AMOLED 120Hz** thanh công cụ đáy tối ưu thao tác một tay.

## Tính năng chính
- **Nhân Mozilla GeckoView hiện đại:** Dùng bản Universal khi Debug (chạy mượt trên cả emulator `x86_64` lẫn máy thật) và mặc định xuất bản `arm64-v8a` khi Release (~55–65MB cho máy Samsung Galaxy).
- **Chặn quảng cáo toàn diện bằng uBlock Origin:** Cài 1 chạm từ AMO, tự bật trong Tab ẩn danh, hỗ trợ mở popup & Dashboard để thêm bộ lọc tiếng Việt (**ABPVN**, **AdGuard Annoyances**).
- **Tối ưu RAM & 120Hz AMOLED:**
  - Tự động ngủ đông tab nền khi vượt quá `MAX_LIVE_TABS = 5` hoặc nhận `onTrimMemory`, Lazy Restore chỉ mở tab đang xem khi khởi động.
  - Cuộn mượt 120Hz bằng `translationY` + `setDynamicToolbarMaxHeight` + `setVerticalClipping` (không resize `GeckoView`).
  - `coverUntilFirstPaint` màu đen thuần `#000000` chống chớp trắng AMOLED.
- **Bảo mật cứng hóa:** ETP Standard + Total Cookie Protection (tùy chọn nâng lên Strict), Safe Browsing, HTTPS-Only, chống giả mạo thanh URL, `FLAG_SECURE` cho Tab ẩn danh, tải file trực tiếp từ luồng Gecko vào `MediaStore.Downloads` (giữ cookie đăng nhập, không cần quyền Storage cũ), chặn spam hộp thoại JS và hỏi xác nhận trước khi mở ứng dụng ngoài.

---

## Tự động Build APK & Tự động Cập nhật GeckoView trên GitHub (0 đồng)

Dự án đi kèm sẵn 2 GitHub Actions workflow chạy hoàn toàn miễn phí trên GitHub (không cần cài thêm ứng dụng bên thứ ba):

1. **`Build & Release NDB Browser APK` (`.github/workflows/build-release.yml`):**
   - Tự động build APK mỗi khi **push lên `main`**, **mở Pull Request**, **tạo tag `v*`**, hoặc **bấm chạy tay (`Run workflow`)**.
   - Luôn đính kèm file `.apk` trong mục **Actions → Chọn lượt chạy → Artifacts** để tải về cài trực tiếp (khi chưa nạp Release Secrets, runner tự tạo `debug.keystore` bằng `keytool` để build APK Debug cài được ngay).
   - Khi tạo tag `v*` hoặc bấm chạy tay tích chọn **Publish APK to GitHub Releases**, APK được tự động đăng lên **GitHub Releases**.
2. **`Auto-Update GeckoView` (`.github/workflows/update-geckoview.yml`):**
   - Tự động chạy **hằng ngày lúc 02:00 UTC (09:00 giờ VN)** (hoặc bấm chạy tay bất cứ lúc nào).
   - Kiểm tra phiên bản GeckoView Stable mới nhất trên Mozilla Maven, tự nâng phiên bản trong `gradle/libs.versions.toml`, tự tăng `versionCode`/`versionName`, **biên dịch kiểm chứng trước**, rồi tự tạo **Pull Request** gắn nhãn `security-update`.

### Bước 1: Bật quyền tạo Pull Request cho GitHub Actions (1 lần duy nhất)
Vào **Repository → Settings → Actions → General → Workflow permissions**:
- Chọn **Read and write permissions**
- Tích chọn **Allow GitHub Actions to create and approve pull requests** → bấm **Save**

### Bước 2: (Khuyên dùng) Tạo Keystore ký APK Release cho máy Samsung
Nếu muốn APK Release `arm64-v8a` nhỏ gọn (~55–65MB) và bật R8 tối ưu:
```bash
keytool -genkey -v -keystore my-upload-key.jks \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -alias upload
```
Chuyển keystore sang chuỗi Base64:
```bash
base64 -w 0 my-upload-key.jks
```
Vào **Repository → Settings → Secrets and variables → Actions** và thêm 3 biến:
- `KEYSTORE_BASE64`: Chuỗi Base64 của `my-upload-key.jks`
- `KEYSTORE_PASSWORD`: Mật khẩu keystore
- `KEY_PASSWORD`: Mật khẩu key alias `upload`

*(Nếu chưa nạp 3 Secrets này, GitHub Actions sẽ tự tạo `debug.keystore` tạm bằng `keytool` để build APK Debug cài đặt bình thường).*

### Bước 3: Tự động cập nhật trên Samsung bằng Obtainium
1. Khi GitHub mở PR nâng cấp GeckoView mới (đã có tích xanh biên dịch thành công), bấm **Merge pull request**.
2. Vào **Actions → Build & Release NDB Browser APK → Run workflow**, tích chọn **Publish APK to GitHub Releases** (hoặc đẩy tag `git tag v1.0.1 && git push origin v1.0.1`).
3. Cài **Obtainium** (GitHub/F-Droid) trên máy Samsung, dán link repo GitHub của dự án → Obtainium sẽ tự báo cập nhật và cài đè giữ nguyên toàn bộ dấu trang, cài đặt và bộ lọc uBlock Origin.

### Bật bộ lọc tiếng Việt trong uBlock Origin
1. Bấm biểu tượng **Khiên** trên thanh địa chỉ → bấm **Bảng điều khiển (Dashboard)**.
2. Vào thẻ **Danh sách bộ lọc (Filter lists)** → mở mục **Khu vực, ngôn ngữ** → tick **VIE: ABPVN List** và **AdGuard Annoyances** → bấm **Áp dụng thay đổi**.
