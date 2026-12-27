# Đặc tả Kỹ thuật & Prompt Xây dựng Trình duyệt Android (GeckoView + uBlock Origin)

> **Hướng dẫn sử dụng với Google AI Studio:**
> Tải file `.md` này lên (hoặc dán toàn bộ nội dung vào AI Studio), chọn model lập trình mạnh nhất bạn có, sau đó yêu cầu triển khai lần lượt theo từng **Giai đoạn (Phase 1 → Phase 5)** ở cuối tài liệu để tránh bị cắt ngắn code và đảm bảo mã nguồn biên dịch được ngay.

---

## 0. Vai trò & Nguyên tắc Sinh Code (Dành cho AI)

Bạn là **Senior Android & Mobile Security Engineer**. Nhiệm vụ của bạn là xây dựng hoàn chỉnh một trình duyệt Android mã nguồn mở, nhẹ, bảo mật cao, dùng nhân **Mozilla GeckoView** và tích hợp sẵn **uBlock Origin**.

**Nguyên tắc bắt buộc khi viết code:**
1. **Không dùng placeholder / stub** cho các phần cốt lõi (đặc biệt là cấu hình bảo mật, tối ưu RAM/tab, delegate và cài đặt WebExtension).
2. **Chi phí 0 đồng (Zero-Cost):** Chỉ dùng thư viện mã nguồn mở miễn phí. Không tích hợp Google Play Services, Firebase, Analytics, Crashlytics hay bất kỳ SDK thu phí/theo dõi nào.
3. **Siêu nhẹ & không phình thư viện (Minimal Dependencies):** Không dùng Hilt/Dagger/Koin, không dùng Jetpack Navigation, không dùng Glide/Coil chỉ để vẽ favicon. Dùng Manual DI thuần Kotlin và `LruCache` nhẹ để đạt thời gian khởi động lạnh (Cold Start) nhanh nhất có thể.
4. **API chính xác theo GeckoView hiện đại:** Sử dụng các API chuẩn của `org.mozilla.geckoview` (không dùng API đã bị xóa như `onInstallPrompt` cũ; phải dùng `onInstallPromptRequest`, `GeckoRuntimeSettings.Builder`, `ContentBlocking.Settings.Builder`, `setPriorityHint`, `coverUntilFirstPaint`, `setDynamicToolbarMaxHeight`, `setVerticalClipping`). Trước khi xuất code cuối, tự rà soát chữ ký hàm của phiên bản GeckoView đã chọn trong `libs.versions.toml`.
5. **Bảo mật & Độ mượt là ưu tiên hàng đầu:** Tuân thủ tuyệt đối mục **5 (Security Hardening)** và mục **6 (Performance & 120Hz Optimization)**.
6. Xuất code theo từng file hoàn chỉnh, ghi rõ đường dẫn tương đối (ví dụ: `app/src/main/java/com/personal/geckobrowser/...`).

---

## 1. Mục tiêu & Đối tượng Sử dụng

- **Thiết bị mục tiêu:** Điện thoại Samsung Galaxy hiện đại (kiến trúc `arm64-v8a`, màn hình AMOLED 120Hz, chạy One UI / Android 10–16).
- **Mục đích:** Thay thế Firefox Android bằng một trình duyệt cá nhân **siêu mượt, khởi động tức thì, ít ăn RAM**, giữ nguyên sức mạnh **chặn quảng cáo tuyệt đối (uBlock Origin)**, thao tác một tay giống Samsung Browser (thanh địa chỉ ở dưới), loại bỏ hoàn toàn rác (Sync, Pocket, AI, telemetry), và **cập nhật vá lỗi bảo mật dễ dàng** chỉ bằng cách nâng version GeckoView.

---

## 2. Stack Công nghệ & Cấu hình Dự án

| Thành phần | Lựa chọn | Lý do |
| :--- | :--- | :--- |
| **Ngôn ngữ** | Kotlin (Coroutines + StateFlow) | An toàn null, chuẩn Android hiện đại |
| **Browser Engine** | `org.mozilla.geckoview:geckoview-arm64-v8a` (Stable) | Chặn quảng cáo qua WebExtension thật; tách ABI `arm64-v8a` giúp giảm APK từ ~150MB xuống ~55–65MB cho máy Samsung |
| **Maven Repo** | `https://maven.mozilla.org/maven2/` | Kho chính thức của Mozilla cho GeckoView |
| **Giao diện (UI)** | **XML + ViewBinding + Material 3** | Ổn định hơn Jetpack Compose khi nhúng `GeckoView` (tránh lỗi z-order `SurfaceView`, lỗi bàn phím IME, lỗi video toàn màn hình và hỗ trợ mượt `setDynamicToolbarMaxHeight`) |
| **SDK Android** | `minSdk = 26`, `compileSdk = 35`, `targetSdk = 35` | Tương thích rộng Android 8+ và hỗ trợ chuẩn bảo mật mới |
| **Lưu trữ cục bộ** | Room (Bookmarks/History), Jetpack DataStore (Settings) | Nhẹ, bất đồng bộ; cookie/session để nhân Gecko tự quản lý trong profile riêng |
| **Gradle** | Kotlin DSL (`.kts`) + Version Catalog (`gradle/libs.versions.toml`) | Dễ nâng cấp phiên bản GeckoView bằng 1 dòng hoặc qua Renovate |

### Lưu ý cấu hình `settings.gradle.kts` & `libs.versions.toml`
- Khai báo `maven("https://maven.mozilla.org/maven2/")` trong `dependencyResolutionManagement`.
- Tách `geckoview` version thành biến riêng trong `gradle/libs.versions.toml` (tra phiên bản Stable mới nhất tại `https://maven.mozilla.org/maven2/org/mozilla/geckoview/geckoview-arm64-v8a/maven-metadata.xml`).
- Hỗ trợ tùy chọn build property `-PuniversalApk=true` nếu sau này cần build đa kiến trúc (`org.mozilla.geckoview:geckoview`), mặc định build `geckoview-arm64-v8a`.

---

## 3. Cấu trúc Thư mục Đề xuất

```text
gecko-browser/
├── .github/
│   └── workflows/
│       └── build-release.yml        # Tự động build & ký APK release miễn phí
├── renovate.json                    # Tự tạo PR khi có bản vá GeckoView mới
├── gradle/
│   └── libs.versions.toml           # Quản lý tập trung phiên bản (1 dòng cho GeckoView)
├── settings.gradle.kts
├── build.gradle.kts
└── app/
    ├── build.gradle.kts
    ├── proguard-rules.pro
    └── src/main/
        ├── AndroidManifest.xml
        ├── res/
        │   ├── layout/              # activity_main, bottom_sheet_tabs, bottom_sheet_menu, dialog_...
        │   ├── values/              # Material 3 Light/Dark/AMOLED themes
        │   └── xml/                 # file_paths.xml (FileProvider)
        └── java/com/personal/geckobrowser/
            ├── BrowserApplication.kt        # Khởi tạo GeckoRuntime singleton & hardening
            ├── core/
            │   ├── GeckoRuntimeProvider.kt  # Cấu hình ETP, HTTPS-Only, SafeBrowsing
            │   ├── TabManager.kt            # Quản lý danh sách Tab thường & Tab ẩn danh
            │   ├── BrowserTab.kt            # Model tab + GeckoSession + SessionState
            │   └── ExtensionManager.kt      # Cài, bật Private Mode & mở UI uBlock Origin
            ├── security/
            │   ├── UrlSecurityHelper.kt     # Chuẩn hóa URL, lọc scheme nguy hiểm, hiển thị origin chống spoofing
            │   └── DownloadHelper.kt        # Tải file an toàn qua DownloadManager / SAF
            ├── data/
            │   ├── db/                      # Room DB: BookmarkEntity, HistoryEntity, DAOs
            │   └── SettingsRepository.kt    # DataStore: Search Engine, HTTPS-Only, Dark Web, History toggle
            └── ui/
                ├── MainActivity.kt          # Host GeckoView, thanh công cụ dưới, Delegates, Fullscreen, FLAG_SECURE
                ├── TabSwitcherSheet.kt      # Quản lý tab (chuyển, đóng, tách Normal / Private)
                ├── ExtensionPopupDialog.kt  # Hiển thị popup / trang cài đặt uBlock Origin
                ├── BookmarksActivity.kt     # Quản lý dấu trang & lịch sử
                └── SettingsActivity.kt      # Cài đặt quyền riêng tư, bộ máy tìm kiếm, xóa dữ liệu
```

---

## 4. Yêu cầu Chức năng (MVP Hoàn chỉnh)

### 4.1. Nhân Trình duyệt & Quản lý Tab
- Khởi tạo **duy nhất 1 `GeckoRuntime`** trong `BrowserApplication` (tránh crash khi tạo lại Activity).
- Hỗ trợ nhiều tab cùng lúc (Tab thường và Tab ẩn danh `usePrivateMode(true)`).
- Hỗ trợ mở link ở tab mới (`NavigationDelegate.onNewSession`), đóng tab, chuyển tab mượt không reload lại trang đang mở.
- Lưu trạng thái phiên (`GeckoSession.SessionState`) cho tab thường khi app bị hệ thống đóng để khôi phục khi mở lại (không lưu trạng thái tab ẩn danh).
- Hỗ trợ xoay màn hình không reload trang (`android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboard|keyboardHidden|uiMode"`).

### 4.2. Tích hợp Chặn Quảng cáo (uBlock Origin)
- Dùng `geckoRuntime.webExtensionController`:
  1. Khi khởi động, gọi `list()` kiểm tra xem extension ID `uBlock0@raymondhill.net` đã tồn tại chưa.
  2. Nếu chưa có, hiển thị nút/banner 1 chạm (hoặc tự khởi chạy trong lần mở đầu) cài đặt trực tiếp từ nguồn chính thức AMO:
     `https://addons.mozilla.org/firefox/downloads/latest/ublock-origin/latest.xpi`
     *(Ưu điểm so với `ensureBuiltIn`: uBlock Origin được phép tự cập nhật bộ lọc và phiên bản từ AMO mà không cần build lại app).*
  3. Sau khi cài thành công, tự động gọi:
     - `setAllowedInPrivateBrowsing(extension, true)` để chặn quảng cáo cả trong Tab ẩn danh.
     - `enable(extension, WebExtensionController.EnableSource.USER)` để đảm bảo luôn bật.
  4. Triển khai `WebExtension.ActionDelegate` và `TabDelegate` để khi bấm vào **biểu tượng Khiên (uBlock)** trên thanh địa chỉ, người dùng có thể mở giao diện popup hoặc dashboard của uBlock Origin (để bật thêm bộ lọc tiếng Việt như **ABPVN**, **AdGuard Annoyances**, hoặc whitelist trang web).
  5. Cho phép người dùng kiểm tra cập nhật extension thủ công (`update(extension)`) trong màn hình Settings.

### 4.3. Giao diện Thân thiện cho Máy Samsung (One UI Style)
- **Thanh công cụ đặt ở đáy màn hình (Bottom Bar)** dễ thao tác bằng một tay:
  - Hàng địa chỉ: Icon bảo mật (ổ khóa HTTPS / cảnh báo HTTP) + Thanh nhập URL/tìm kiếm + Nút Reload/Stop + Nút Khiên (uBlock Origin).
  - Hàng điều hướng gọn: Back, Forward, Nút số Tab (mở `TabSwitcherSheet`), Nút Menu (3 gạch/3 chấm).
- Tự ẩn/hiện thanh công cụ khi cuộn trang bằng `geckoView.setDynamicToolbarMaxHeight(...)` (có tùy chọn tắt trong Settings nếu người dùng thích thanh cố định).
- Hỗ trợ **Dark Mode theo hệ thống** + nền đen AMOLED cho màn hình Samsung + đồng bộ `preferredColorScheme` xuống Gecko.
- **Video toàn màn hình:** Xử lý `ContentDelegate.onFullScreen` (ẩn system bars qua `WindowInsetsControllerCompat`, tự xoay ngang khi xem video fullscreen, thoát fullscreen khôi phục hướng cũ).
- **Menu chính:** Tab mới, Tab ẩn danh mới, Chế độ máy tính (Desktop Site toggle), Tìm trong trang (`sessionFinder`), Chia sẻ URL, Lưu Bookmark, Tải xuống, Cài đặt uBlock Origin, Cài đặt trình duyệt, Xóa nhanh dữ liệu duyệt web.
- **Tải file & Chọn file upload:**
  - `ContentDelegate.onExternalResponse`: Hiển thị hộp thoại xác nhận tên file/nguồn trước khi tải bằng Android `DownloadManager` (lưu vào thư mục `Downloads` công cộng, không cần xin quyền storage cũ trên Android 10+).
  - `PromptDelegate.onFilePrompt`: Dùng Activity Result API (`ActivityResultContracts.OpenDocument` / `OpenMultipleDocuments`) để upload file lên web.

---

## 5. Yêu cầu Bảo mật (Security Hardening — BẮT BUỘC)

### 5.1. Bảo mật ở Tầng Nhân Gecko (`GeckoRuntimeSettings` & `ContentBlocking`)
- **Enhanced Tracking Protection (ETP) tối ưu tránh lọc trùng:** Mặc định bật `ContentBlocking.EtpLevel.STANDARD` kết hợp **Total Cookie Protection** (`ACCEPT_FIRST_PARTY_AND_ISOLATE_OTHERS`) để Gecko cô lập cookie & chống tracker nền, đồng thời **giao lớp chặn quảng cáo/script chính cho uBlock Origin** (tránh lọc trùng gây tốn CPU/độ trễ và hạn chế vỡ trang). Cung cấp tùy chọn nâng lên `STRICT` trong Settings cho người dùng muốn bật thêm.
- **Safe Browsing:** Bật mặc định chống phishing & malware (`ContentBlocking.SafeBrowsing.DEFAULT`).
- **Cookie Banner Handling:** Bật tự động từ chối banner cookie nếu phiên bản GeckoView hỗ trợ.
- **HTTPS-Only Mode:** Bật mặc định trên toàn bộ tab (có thể cho phép người dùng hạ cấp tạm thời cho một site cụ thể qua trang cảnh báo của Gecko).
- **Chống rò rỉ thông tin & Telemetry:**
  - `remoteDebuggingEnabled(BuildConfig.DEBUG)` (tắt tuyệt đối trên bản Release).
  - `consoleOutput(BuildConfig.DEBUG)`.
  - `aboutConfigEnabled(false)` trên bản Release (hoặc khóa sau xác nhận nâng cao).
  - Không gửi crash report / telemetry ra ngoài (`telemetryDelegate(null)`).

### 5.2. Bảo mật ở Tầng Android & Giao diện (Phần tự viết)
1. **Chống giả mạo thanh địa chỉ (Anti URL Spoofing):**
   - Thanh URL **chỉ được cập nhật từ `NavigationDelegate.onLocationChange`** (kết hợp trạng thái bảo mật từ `ProgressDelegate.onSecurityChange`), tuyệt đối không lấy từ tiêu đề trang.
   - Làm nổi bật tên miền chính (host/origin) và cảnh báo rõ ràng bằng màu/icon nếu trang dùng `http://` hoặc chứng chỉ không tin cậy.
   - Xử lý an toàn các URL cực dài hoặc chứa ký tự RTL / homograph (hiển thị Punycode hoặc host rõ ràng).
2. **Không bao giờ bỏ qua lỗi SSL/TLS:**
   - Không viết code bypass lỗi chứng chỉ. Mọi lỗi TLS/network đi qua `NavigationDelegate.onLoadError` và hiển thị trang cảnh báo an toàn.
3. **Kiểm soát chặt cài đặt WebExtension (`PromptDelegate`):**
   - Trong `WebExtensionController.PromptDelegate.onInstallPromptRequest`: **Tuyệt đối không tự động duyệt mọi extension.**
   - Luôn hiển thị hộp thoại Material AlertDialog nêu rõ tên extension, ID, quyền yêu cầu (`permissions`, `origins`) để người dùng bấm xác nhận — ngoại trừ trường hợp duy nhất là người dùng vừa chủ động bấm nút cài uBlock Origin từ app VÀ xác minh đúng `extension.id == "uBlock0@raymondhill.net"` tải từ `https://addons.mozilla.org/`.
4. **Bảo vệ Tab Ẩn danh (Zero-Leak Private Mode):**
   - Khi tab đang hiển thị là Tab ẩn danh, tự động bật `WindowManager.LayoutParams.FLAG_SECURE` để chặn chụp màn hình, quay màn hình và ẩn nội dung xem trước trong màn hình đa nhiệm (Recents). Khi chuyển về Tab thường thì gỡ `FLAG_SECURE`.
   - Không ghi URL/tiêu đề từ Tab ẩn danh vào Room History hoặc gợi ý tìm kiếm.
   - Khi đóng hết Tab ẩn danh, gọi `geckoRuntime.storageController.clearData(...)` (hoặc xóa sạch session ẩn danh) và hủy toàn bộ tham chiếu trong bộ nhớ.
5. **Lọc Scheme & Intent an toàn:**
   - Chặn external Intent truyền vào các scheme nguy hiểm (`file://`, `content://`, `javascript:`, `data:`). Chỉ nhận `http://` và `https://` khi trình duyệt được gọi từ app khác.
   - Khi trang web gọi `intent://`, `tel:`, `mailto:`, hoặc app link ngoài (`onLoadRequest`): Không tự động mở app ngoài âm thầm; hiển thị hộp thoại xác nhận rõ tên ứng dụng đích hoặc bỏ qua nếu không hợp lệ.
6. **Hardening `AndroidManifest.xml` & Release Build:**
   - `android:allowBackup="false"` và `android:dataExtractionRules` chặn sao lưu đám mây dữ liệu trình duyệt.
   - `android:usesCleartextTraffic="false"` ở tầng app Android.
   - Khai báo tường minh `android:exported="true/false"` cho mọi Activity/Receiver/Provider.
   - Bật R8 (`isMinifyEnabled = true`, `isShrinkResources = true`) cho bản `release` kèm luật ProGuard giữ các lớp cần thiết của GeckoView.
7. **Chống treo trình duyệt do hộp thoại JS (`PromptDelegate`):**
   - Giới hạn tần suất hoặc cung cấp nút *"Chặn thêm hộp thoại từ trang này"* cho `alert` / `confirm` / `prompt`.

---

## 6. Tối ưu Hiệu năng, RAM & Độ mượt 120Hz (BẮT BUỘC)

Để trình duyệt nhẹ, mở nhanh và mượt rõ rệt hơn Firefox Android trên màn hình 120Hz Samsung:

### 6.1. Quản lý RAM & Ngủ đông Tab nền (Tab Hibernation + Lazy Restore)
- **Ưu tiên tiến trình chuẩn xác:**
  - Tab đang hiển thị (active tab): gọi `session.setActive(true)` và `session.setPriorityHint(GeckoSession.PRIORITY_HIGH)`.
  - Mọi tab nền: lập tức gọi `session.setActive(false)` và `session.setPriorityHint(GeckoSession.PRIORITY_DEFAULT)`.
- **Giới hạn số `GeckoSession` sống đồng thời (ví dụ tối đa `MAX_LIVE_TABS = 5`):**
  - Mỗi `BrowserTab` luôn lưu sẵn `url`, `title`, `sessionState: GeckoSession.SessionState?`, `lastAccessedAt`.
  - Khi người dùng mở quá `MAX_LIVE_TABS`, tự động **ngủ đông (hibernate)** tab nền ít dùng nhất: lưu `SessionState`, gọi `session.close()`, gán `session = null` để giải phóng ngay tiến trình content của Gecko.
  - **Lazy Restore khi khởi động app & khi chạm tab ngủ đông:** Lúc mở app, chỉ `open(runtime)` và `restoreState(...)` cho **duy nhất tab đang chọn**; các tab khác chỉ giữ metadata nhẹ trong `TabManager`, chỉ khởi tạo lại `GeckoSession` khi người dùng thực sự chuyển sang tab đó.
- **Phản ứng khi máy thiếu RAM:** Đăng ký `ComponentCallbacks2.onTrimMemory(level)` trong `BrowserApplication` — khi nhận `TRIM_MEMORY_RUNNING_LOW` / `TRIM_MEMORY_UI_HIDDEN`, chủ động ngủ đông toàn bộ tab nền (giữ nguyên tab đang xem).

### 6.2. Cuộn 120Hz Mượt & Ẩn/Hiện Thanh Công cụ Thuần GPU
- **Cấm tuyệt đối resize `GeckoView` khi cuộn:** Không bao giờ thay đổi `layoutParams.height`, `padding` hay `margin` của `GeckoView` trong lúc người dùng cuộn trang (sẽ ép Gecko re-layout toàn trang gây khựng khung hình).
- **Cách làm chuẩn:**
  - Đặt `GeckoView` cố định toàn vùng hiển thị (`match_parent`).
  - Khai báo chiều cao thanh công cụ đáy bằng `geckoView.setDynamicToolbarMaxHeight(toolbarHeightPx)`.
  - Khi thanh công cụ trượt ẩn/hiện, chỉ biến đổi `bottomBar.translationY` thuần GPU và đồng bộ `geckoView.setVerticalClipping(-visibleToolbarHeightPx)` để phần tử `position: fixed; bottom: 0` trên trang web bám sát thanh công cụ mà không giật.

### 6.3. Chống Chớp Trắng (Zero-Flash) & Khởi động Lạnh Tức thì (Fast Cold Start)
- **Không chớp trắng AMOLED:** Gọi `geckoView.coverUntilFirstPaint(bgColor)` với màu nền khớp chủ đề hiện tại (`#000000` ở chế độ AMOLED Dark, `#FFFFFF` ở Light) mỗi khi gắn session mới hoặc chuyển tab.
- **Main Thread cực sạch lúc khởi động:**
  - Trong `Application.onCreate()`: chỉ khởi tạo nhẹ `GeckoRuntimeProvider` (lazy/singleton) và đăng ký `onTrimMemory`.
  - Không đọc Room DB đồng bộ, không block đọc DataStore, không tải danh sách lịch sử trên Main Thread.
  - Kiểm tra/cài đặt `uBlock Origin` và khôi phục danh sách metadata tab nền chạy bất đồng bộ trên `Dispatchers.IO` **sau khi frame đầu tiên của `MainActivity` đã vẽ xong**.
- **Loại bỏ thư viện phình bloat:** Không dùng Hilt/Dagger, Navigation Component hay thư viện tải ảnh lớn. Favicon tải bất đồng bộ, thu nhỏ về `48x48dp` và cache bằng `android.util.LruCache` (tối đa ~4MB).

### 6.4. Giao diện Phẳng & Không Gây Jank ở 120Hz
- Layout `activity_main.xml` phẳng (1 cấp `CoordinatorLayout` / `ConstraintLayout`, không lồng `LinearLayout` có `layout_weight`).
- Thanh tiến trình tải trang (`ProgressBar` mảnh 2dp phía trên thanh địa chỉ) dùng animation thuộc tính `scaleX` / `alpha` mượt trên RenderThread, tránh gọi `requestLayout()` liên tục mỗi lần `onProgressChange` bắn sự kiện.
- Không cấp phát object nặng hoặc truy vấn DB trong các callback tần suất cao (`onProgressChange`, `onScroll`, `onLocationChange`).

---

## 7. Tự động hóa Cập nhật Bảo mật (Chi phí 0 đồng)

AI cần tạo thêm 2 file cấu hình DevOps đi kèm trong repo:

1. **`renovate.json`** (ưu tiên hơn Dependabot vì hỗ trợ tốt Maven repo tùy chỉnh của Mozilla):
   - Theo dõi `gradle/libs.versions.toml` cho package `org.mozilla.geckoview:*` tại `https://maven.mozilla.org/maven2/`.
   - Tự động mở Pull Request ngay khi có bản GeckoView Stable mới (kèm label `security-update`).
2. **`.github/workflows/build-release.yml`:**
   - Chạy khi push tag `v*` hoặc chạy thủ công (`workflow_dispatch`).
   - Thiết lập JDK 17 + Android SDK trên runner `ubuntu-latest` (miễn phí).
   - Giải mã keystore từ GitHub Secrets (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`) — nếu chưa cấu hình secrets khi test PR thì build APK debug để kiểm tra biên dịch.
   - Build `./gradlew assembleRelease` (chỉ kiến trúc `arm64-v8a`) và tự động phát hành file `.apk` đã ký lên **GitHub Releases**.
3. **Hướng dẫn cài trên máy Samsung bằng Obtainium:**
   - Cài app mã nguồn mở **Obtainium** (GitHub/F-Droid), dán link repo GitHub của dự án → mỗi khi duyệt PR nâng GeckoView và tạo tag release, Obtainium sẽ tự báo cập nhật và cài đè giữ nguyên toàn bộ dữ liệu & uBlock Origin.

---

## 8. Lộ trình Yêu cầu AI Studio Triển khai (Chạy từng Phase)

Khi làm việc trong AI Studio, hãy yêu cầu thực hiện tuần tự từng bước sau (không gộp tất cả trong 1 lượt trả lời):

- **Phase 1 — Khung dự án & Gradle:** Tạo `settings.gradle.kts`, `build.gradle.kts`, `gradle/libs.versions.toml` (tra và dùng phiên bản GeckoView Stable hợp lệ, giữ danh sách dependency tối giản — không Hilt/Glide/Navigation), `app/build.gradle.kts`, `proguard-rules.pro`, `AndroidManifest.xml`, `file_paths.xml`.
- **Phase 2 — Core Engine, Tab Hibernation & uBlock Origin:** Tạo `BrowserApplication.kt` (kèm `onTrimMemory`), `GeckoRuntimeProvider.kt` (ETP Standard + Total Cookie Protection + HTTPS-Only + SafeBrowsing), `BrowserTab.kt`, `TabManager.kt` (đầy đủ `setActive`, `setPriorityHint`, `MAX_LIVE_TABS = 5` auto-hibernation và Lazy Restore), `ExtensionManager.kt`, `UrlSecurityHelper.kt`.
- **Phase 3 — Giao diện Chính 120Hz & Delegates:** Tạo toàn bộ layout XML Material 3 phẳng (Bottom bar, Tab switcher, Menu, Dialogs, AMOLED Dark theme), `MainActivity.kt` (đầy đủ Delegates, `coverUntilFirstPaint`, ẩn/hiện thanh địa chỉ bằng `translationY` + `setDynamicToolbarMaxHeight` + `setVerticalClipping`, Fullscreen video, `FLAG_SECURE`, tải tác vụ phụ sau frame đầu), `TabSwitcherSheet.kt`, `ExtensionPopupDialog.kt`.
- **Phase 4 — Dữ liệu, Tải xuống & Cài đặt:** Tạo Room DB (Bookmarks, History), `SettingsRepository.kt`, `DownloadHelper.kt`, `BookmarksActivity.kt`, `SettingsActivity.kt` (chọn Search Engine, HTTPS-Only, ETP Standard/Strict, bật/tắt ẩn thanh địa chỉ, xóa dữ liệu, cập nhật uBlock).
- **Phase 5 — CI/CD & Tự kiểm tra Bảo mật/Hiệu năng:** Tạo `renovate.json`, `.github/workflows/build-release.yml`, `README.md` (hướng dẫn tạo keystore, nạp GitHub Secrets, gắn Obtainium) và tự rà soát lại toàn bộ code theo **Checklist Bảo mật (Mục 5)** và **Checklist Siêu mượt & Tiết kiệm RAM (Mục 6)**.
