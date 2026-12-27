# GeckoLite — Trình duyệt Android GeckoView + uBlock Origin

**GeckoLite** là trình duyệt Android mã nguồn mở siêu nhẹ, không telemetry, dùng nhân **Mozilla GeckoView**, tích hợp sẵn **uBlock Origin** (tự cập nhật từ Mozilla AMO) và giao diện **Material 3 AMOLED 120Hz** thanh công cụ đáy tối ưu thao tác một tay.

## Tính năng chính
- **Nhân Mozilla GeckoView hiện đại:** Dùng bản Universal khi Debug (chạy mượt trên cả emulator `x86_64` lẫn máy thật) và mặc định xuất bản `arm64-v8a` khi Release (~55–65MB cho máy Samsung Galaxy).
- **Chặn quảng cáo toàn diện bằng uBlock Origin:** Cài 1 chạm từ AMO, tự bật trong Tab ẩn danh, hỗ trợ mở popup & Dashboard để thêm bộ lọc tiếng Việt (**ABPVN**, **AdGuard Annoyances**).
- **Tối ưu RAM & 120Hz AMOLED:**
  - Tự động ngủ đông tab nền khi vượt quá `MAX_LIVE_TABS = 5` hoặc nhận `onTrimMemory`, Lazy Restore chỉ mở tab đang xem khi khởi động.
  - Cuộn mượt 120Hz bằng `translationY` + `setDynamicToolbarMaxHeight` + `setVerticalClipping` (không resize `GeckoView`).
  - `coverUntilFirstPaint` màu đen thuần `#000000` chống chớp trắng AMOLED.
- **Bảo mật cứng hóa:** ETP Standard + Total Cookie Protection (tùy chọn nâng lên Strict), Safe Browsing, HTTPS-Only, chống giả mạo thanh URL, `FLAG_SECURE` cho Tab ẩn danh, tải file trực tiếp từ luồng Gecko vào `MediaStore.Downloads` (giữ cookie đăng nhập, không cần quyền Storage cũ), chặn spam hộp thoại JS và hỏi xác nhận trước khi mở ứng dụng ngoài.

---

## Hướng dẫn Thiết lập Tự động Build & Cập nhật 0 đồng

### 1. Tạo Keystore ký APK Release (chỉ làm 1 lần)
```bash
keytool -genkey -v -keystore my-upload-key.jks \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -alias upload
```

Chuyển file keystore sang chuỗi Base64:
```bash
base64 -w 0 my-upload-key.jks
```

### 2. Nạp GitHub Secrets
Vào **Repository → Settings → Secrets and variables → Actions** và thêm 3 biến:
- `KEYSTORE_BASE64`: Chuỗi Base64 của `my-upload-key.jks`
- `KEYSTORE_PASSWORD`: Mật khẩu keystore
- `KEY_PASSWORD`: Mật khẩu key alias `upload`

### 3. Kích hoạt Renovate tự vá bảo mật GeckoView
Cài app **Mend Renovate** miễn phí cho repository GitHub của bạn. File `renovate.json` đã cấu hình sẵn để theo dõi `org.mozilla.geckoview:*` tại `https://maven.mozilla.org/maven2/` và tự mở Pull Request gắn nhãn `security-update` mỗi khi Mozilla phát hành bản vá mới.

### 4. Phát hành & Cập nhật tự động trên Samsung bằng Obtainium
1. Sau khi merge PR cập nhật GeckoView, tạo tag release mới:
   ```bash
   git tag v1.0.1 && git push origin v1.0.1
   ```
2. GitHub Actions tự động build APK `arm64-v8a` đã ký và đính kèm lên **GitHub Releases**.
3. Cài **Obtainium** (từ GitHub/F-Droid) trên máy Samsung, dán link repo GitHub của dự án → Obtainium sẽ tự báo cập nhật và cài đè giữ nguyên toàn bộ dấu trang, cài đặt và bộ lọc uBlock Origin.

### 5. Bật bộ lọc tiếng Việt trong uBlock Origin
1. Bấm biểu tượng **Khiên** trên thanh địa chỉ → bấm **Bảng điều khiển (Dashboard)**.
2. Vào thẻ **Danh sách bộ lọc (Filter lists)** → mở mục **Khu vực, ngôn ngữ** → tick **VIE: ABPVN List** và mục **Phiền toái (AdGuard Annoyances)** → bấm **Áp dụng thay đổi**.

### Build đa kiến trúc (tùy chọn)
```bash
./gradlew assembleRelease -PuniversalApk=true
```
