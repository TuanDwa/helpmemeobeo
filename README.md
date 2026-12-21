# QuickScreenTrans (HyperOS CN)

Ứng dụng dịch màn hình siêu nhanh, nhẹ, không quảng cáo dành cho **Xiaomi HyperOS nội địa (ROM Trung Quốc)**, sử dụng Kotlin + Jetpack Compose + Quick Settings Tile **"Dịch nhanh"**.

## Tính năng chính
- **Chụp không cần MediaProjection**: Dùng `AccessibilityService.takeScreenshot` (Android 11 / `minSdk 30`+) nên không bị hỏi lại quyền quay màn hình mỗi lần dịch.
- **Thu gọn Control Center tự động**: Dùng `GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE` (API 31+) kèm độ trễ tinh chỉnh được (`250ms–800ms`, mặc định `450ms`) để tránh chụp dính thanh điều khiển HyperOS.
- **2 chế độ dịch chuyển đổi ngay trên Overlay Bottom Sheet (không cần chụp lại)**:
  1. **Nhanh - ML Kit (Offline)**: `ChineseTextRecognizerOptions` (đọc tốt cả tiếng Trung Giản/Phồn thể và tiếng Anh) + ML Kit Language ID + ML Kit Translate offline (`< 0.5–1s` sau khi tải gói ngôn ngữ).
  2. **Sâu - Gemini AI (`gemini-3.5-flash-lite`, đổi được trong Cài đặt)**: Gửi ảnh chụp màn hình nén JPEG (≤1280px) kèm prompt tối ưu cho giao diện mua sắm/giao tiếp Trung Quốc (Taobao, 得物 Dewu, Pinduoduo, WeChat) — tự fallback sang text OCR nếu không có ảnh.
- **Overlay Bottom Sheet gọn nhẹ**: Có nút chuyển nhanh `[Nhanh - ML Kit]` / `[Sâu - Gemini AI]`, nút Copy bản dịch, nút Đóng nhanh và chạm ra vùng tối bên ngoài để tắt.

## Cấu trúc thư mục
```text
QuickScreenTrans/
├── .github/workflows/build-apk.yml   # Tự động build Debug APK bằng GitHub Actions
├── build.gradle.kts
├── settings.gradle.kts
├── gradle.properties
├── gradle/wrapper/gradle-wrapper.properties
└── app/
    ├── build.gradle.kts
    ├── proguard-rules.pro
    └── src/main/
        ├── AndroidManifest.xml
        ├── res/
        │   ├── drawable/ (ic_translate_tile.xml, ic_launcher_foreground.xml)
        │   ├── mipmap-anydpi-v26/ic_launcher.xml
        │   ├── values/ (colors.xml, strings.xml, themes.xml)
        │   └── xml/accessibility_service_config.xml
        └── java/com/quickscreentrans/app/
            ├── QuickScreenTransApp.kt
            ├── data/
            │   ├── AppSettings.kt
            │   └── SettingsRepository.kt
            ├── overlay/
            │   └── OverlayController.kt
            ├── service/
            │   ├── ScreenCaptureAccessibilityService.kt
            │   └── ScreenTranslateTileService.kt
            ├── translation/
            │   ├── TranslationModels.kt
            │   ├── MlKitTranslationProvider.kt
            │   ├── GeminiTranslationProvider.kt
            │   └── TranslationEngine.kt
            ├── ui/
            │   ├── MainActivity.kt
            │   └── theme/Theme.kt
            └── util/
                └── HyperOsPermissionHelper.kt
```

## Cách 1: Build APK tự động bằng GitHub Actions (không cần Android Studio)
1. Tạo repository mới trên GitHub.
2. Push toàn bộ thư mục `QuickScreenTrans` lên nhánh `main` (hoặc `master`).
3. Vào tab **Actions** → chọn workflow **Build Android APK** → chờ chạy xong (~3–5 phút).
4. Tải artifact **`QuickScreenTrans-debug-apk`** (`app-debug.apk`) về và cài trực tiếp lên điện thoại Xiaomi HyperOS.

*(Bạn cũng có thể bấm **Run workflow** thủ công trong tab Actions nhờ `workflow_dispatch`.)*

## Cách 2: Build bằng Android Studio
1. Mở thư mục `QuickScreenTrans` trong **Android Studio Ladybug / Meerkat** (JDK 17).
2. Chờ Gradle Sync hoàn tất.
3. Chọn **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
4. File APK xuất ra tại `app/build/outputs/apk/debug/app-debug.apk`.

## Thiết lập trên Xiaomi HyperOS nội địa sau khi cài APK
1. Mở **QuickScreenTrans**, lần lượt bấm cấp đủ 4 mục:
   - **Quyền Trợ năng (Accessibility)** → bật `QuickScreenTrans - Chụp dịch nhanh`.
   - **Hiển thị trên ứng dụng khác (Overlay)** → Cho phép.
   - **Tự khởi chạy (Autostart)** → Bật cho QuickScreenTrans.
   - **Không hạn chế pin (No restrictions)** → Chọn *Không hạn chế*.
2. Mở **Đa nhiệm (Recents)** → nhấn giữ thẻ QuickScreenTrans → bấm biểu tượng **Ổ khóa** để HyperOS không tắt dịch vụ nền.
3. (Khuyến nghị) Bấm **Tải sẵn gói Trung / Anh → Việt** trong app để chế độ ML Kit đạt tốc độ `< 1s` kể cả khi không có mạng.
4. Nếu muốn dùng chế độ **Sâu - Gemini AI**, dán API Key từ Google AI Studio vào mục số 4 và bấm **Lưu API Key**.
5. Vuốt **Control Center** xuống → bấm **Edit** → kéo nút **Dịch nhanh** ra thanh chính.
