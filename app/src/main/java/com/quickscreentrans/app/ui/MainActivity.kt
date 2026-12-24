package com.quickscreentrans.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.RocketLaunch
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.quickscreentrans.app.QuickScreenTransApp
import com.quickscreentrans.app.data.AppSettings
import com.quickscreentrans.app.data.DEFAULT_GEMINI_MODEL
import com.quickscreentrans.app.data.LanguageOption
import com.quickscreentrans.app.data.SupportedLanguages
import com.quickscreentrans.app.data.TranslationMode
import com.quickscreentrans.app.service.ScreenCaptureAccessibilityService
import com.quickscreentrans.app.translation.OfflineModelStatus
import com.quickscreentrans.app.ui.theme.QuickScreenTransTheme
import com.quickscreentrans.app.util.CrashLogger
import com.quickscreentrans.app.util.HyperOsPermissionHelper
import kotlinx.coroutines.launch
import kotlin.math.roundToLong

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as QuickScreenTransApp

        setContent {
            QuickScreenTransTheme {
                MainScreen(app = app)
            }
        }
    }
}

private data class PermissionSnapshot(
    val accessibilityEnabled: Boolean = false,
    val accessibilityConnected: Boolean = false,
    val overlayGranted: Boolean = false,
    val batteryUnrestricted: Boolean = false
) {
    val allCoreReady: Boolean
        get() = accessibilityEnabled && overlayGranted
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainScreen(app: QuickScreenTransApp) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val settings by app.settingsRepository.settingsFlow.collectAsState(initial = AppSettings())

    var perms by remember { mutableStateOf(PermissionSnapshot()) }
    var modelStatus by remember { mutableStateOf(OfflineModelStatus()) }
    var modelBusy by remember { mutableStateOf(false) }
    var modelMessage by remember { mutableStateOf("") }

    var apiKeyDraft by remember { mutableStateOf("") }
    var apiKeyLoaded by remember { mutableStateOf(false) }
    var geminiModelDraft by remember { mutableStateOf(DEFAULT_GEMINI_MODEL) }
    var modelLoaded by remember { mutableStateOf(false) }
    var showApiKey by remember { mutableStateOf(false) }
    var lastCrashLog by remember { mutableStateOf<String?>(null) }
    var selectedTab by remember { mutableStateOf(0) } // 0 = Trang chủ, 1 = Cài đặt

    LaunchedEffect(settings.geminiApiKey) {
        if (!apiKeyLoaded) {
            apiKeyDraft = settings.geminiApiKey
            apiKeyLoaded = true
        }
    }

    LaunchedEffect(settings.geminiModel) {
        if (!modelLoaded) {
            geminiModelDraft = settings.geminiModel
            modelLoaded = true
        }
    }

    fun refreshPermissions() {
        perms = PermissionSnapshot(
            accessibilityEnabled = HyperOsPermissionHelper.isAccessibilityEnabled(context),
            accessibilityConnected = ScreenCaptureAccessibilityService.isConnected(),
            overlayGranted = HyperOsPermissionHelper.isOverlayGranted(context),
            batteryUnrestricted = HyperOsPermissionHelper.isIgnoringBatteryOptimizations(context)
        )
        lastCrashLog = CrashLogger.getLastCrash(context)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshPermissions()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) {
        refreshPermissions()
        modelStatus = app.translationEngine.checkOfflineModels()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "SestoTrans",
                            fontWeight = FontWeight.ExtraBold
                        )
                        Text(
                            text = "Tối ưu Xiaomi HyperOS nội địa",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { selectedTab = if (selectedTab == 1) 0 else 1 }) {
                        Icon(
                            imageVector = Icons.Rounded.Settings,
                            contentDescription = "Cài đặt",
                            tint = if (selectedTab == 1) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Thanh chuyển nhanh 2 mục kiểu SestoTools: Trang chủ | Cài đặt
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    label = { Text("Trang chủ", fontWeight = FontWeight.SemiBold) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.Translate,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    modifier = Modifier.weight(1f)
                )
                FilterChip(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    label = { Text("Cài đặt", fontWeight = FontWeight.SemiBold) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.Settings,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    modifier = Modifier.weight(1f)
                )
            }

            if (selectedTab == 0) {
                StatusBannerCard(perms = perms)

                val crashTrace = lastCrashLog
                if (!crashTrace.isNullOrBlank()) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF450A0A)),
                        border = BorderStroke(1.dp, Color(0xFFFB7185))
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "Phát hiện lỗi crash ở lần dùng trước (Crash Logger)",
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFFFECDD3),
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = crashTrace,
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFFFFE4E6)
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = {
                                        runCatching {
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            cm?.setPrimaryClip(ClipData.newPlainText("SestoTrans-CrashLog", crashTrace))
                                            Toast.makeText(context, "Đã copy crash log", Toast.LENGTH_SHORT).show()
                                        }.onFailure {
                                            Toast.makeText(context, "Không thể copy log", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Text("Copy log lỗi")
                                }
                                OutlinedButton(
                                    onClick = {
                                        CrashLogger.clearLastCrash(context)
                                        lastCrashLog = null
                                    },
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Text("Xóa log")
                                }
                            }
                        }
                    }
                }

                // 1. Checklist cấp quyền HyperOS
                SectionCard(title = "1. Checklist cấp quyền (HyperOS CN)") {
                    PermissionRow(
                        icon = Icons.Rounded.AccessibilityNew,
                        title = "Quyền Trợ năng (Accessibility)",
                        subtitle = if (perms.accessibilityEnabled) {
                            if (perms.accessibilityConnected) "Đã bật và đang hoạt động" else "Đã bật — hãy chờ hoặc bật lại nếu HyperOS vừa kill nền"
                        } else {
                            "Dùng takeScreenshot API (Android 11+) để không bị hỏi quyền quay màn hình mỗi lần"
                        },
                        granted = perms.accessibilityEnabled,
                        buttonText = if (perms.accessibilityEnabled) "Mở lại" else "Cấp quyền",
                        onClick = { HyperOsPermissionHelper.openAccessibilitySettings(context) }
                    )

                    PermissionRow(
                        icon = Icons.Rounded.Layers,
                        title = "Hiển thị trên ứng dụng khác (Overlay)",
                        subtitle = if (perms.overlayGranted) {
                            "Đã cấp quyền hiển thị thẻ dịch nổi"
                        } else {
                            "Bắt buộc để hiện Overlay kết quả dịch"
                        },
                        granted = perms.overlayGranted,
                        buttonText = if (perms.overlayGranted) "Đã cấp" else "Cấp quyền",
                        onClick = { HyperOsPermissionHelper.openOverlaySettings(context) }
                    )

                    PermissionRow(
                        icon = Icons.Rounded.RocketLaunch,
                        title = "Tự khởi chạy (Autostart)",
                        subtitle = "Vào Bảo mật HyperOS và bật Tự khởi chạy để phím tắt không mất kết nối",
                        granted = perms.batteryUnrestricted,
                        buttonText = "Mở Autostart",
                        onClick = { HyperOsPermissionHelper.openHyperOsAutostartSettings(context) },
                        showStatusBadge = false
                    )

                    PermissionRow(
                        icon = Icons.Rounded.BatteryChargingFull,
                        title = "Không hạn chế pin (No Restrictions)",
                        subtitle = if (perms.batteryUnrestricted) {
                            "Đã tắt tối ưu pin Android. Trên HyperOS nhớ chọn thêm 'Không hạn chế'."
                        } else {
                            "Chọn 'Không hạn chế / No restrictions' để tránh bị đóng băng dịch vụ nền"
                        },
                        granted = perms.batteryUnrestricted,
                        buttonText = "Chỉnh pin",
                        onClick = { HyperOsPermissionHelper.openBatteryNoRestrictionsSettings(context) }
                    )
                }

                // 2. Gói dịch Offline ML Kit
                SectionCard(title = "2. Gói dịch Offline ML Kit (Siêu nhanh < 1s)") {
                    Text(
                        text = buildString {
                            append("Trung: ${if (modelStatus.hasChinese) "Đã tải" else "Chưa tải"} • ")
                            append("Anh: ${if (modelStatus.hasEnglish) "Đã tải" else "Chưa tải"} • ")
                            append("VN: ${if (modelStatus.hasVietnamese) "Đã tải" else "Chưa tải"}")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (modelStatus.allReady) Color(0xFF34D399) else MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    if (modelMessage.isNotBlank()) {
                        Text(
                            text = modelMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }

                    Button(
                        onClick = {
                            if (modelBusy) return@Button
                            modelBusy = true
                            modelMessage = "Đang kiểm tra và tải gói ngôn ngữ..."
                            scope.launch {
                                val result = app.translationEngine.downloadOfflineModels { status ->
                                    modelMessage = status
                                }
                                modelBusy = false
                                result.fold(
                                    onSuccess = { status ->
                                        modelStatus = status
                                        modelMessage = "Đã sẵn sàng dịch offline ZH / EN ↔ VN!"
                                    },
                                    onFailure = { err ->
                                        modelMessage = "Lỗi tải gói: ${err.localizedMessage}"
                                    }
                                )
                            }
                        },
                        enabled = !modelBusy,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        if (modelBusy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Đang tải...")
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.CloudDownload,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(if (modelStatus.allReady) "Kiểm tra lại gói Offline" else "Tải sẵn gói ZH / EN → VN")
                        }
                    }
                }

                // 3. Hướng dẫn đưa 3 nút độc lập lên Control Center
                SectionCard(title = "3. Cách đưa 3 nút độc lập lên Control Center HyperOS") {
                    Text(
                        text = "1. Vuốt góc phải màn hình xuống để mở Control Center HyperOS.\n" +
                            "2. Bấm biểu tượng Chỉnh sửa (cây bút / Edit).\n" +
                            "3. Kéo 3 phím tắt độc lập lên khu vực nút chính:\n" +
                            "   • \"Dịch màn hình\" (mở thanh nổi dịch nhanh ZH → VN / EN → VN; bấm Copy để đóng băng & nhấn giữ 0.5s chọn Copy Gốc / Copy Dịch)\n" +
                            "   • \"Dịch bàn phím\" (công tắc Bật/Tắt dịch chat tại chỗ VN⇄ZH / VN⇄EN / ZH⇄EN)\n" +
                            "   • \"Khoanh AI\" (khoanh vùng màn hình hỏi Gemini đa lượt)\n" +
                            "4. Mẹo giữ nền trên HyperOS nội địa: mở Đa nhiệm → giữ thẻ SestoTrans → bấm ổ Khóa.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                // === TAB CÀI ĐẶT (PHONG CÁCH SESTOTOOLS) ===

                // 1. Giao diện & Hiệu năng (Công tắc Kính lỏng tiết kiệm pin)
                SectionCard(title = "Giao diện & Hiệu năng") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Hiệu ứng Kính lỏng (Liquid Glass)",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "Tắt để giảm tải GPU và tiết kiệm pin",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Switch(
                            checked = settings.liquidGlassEnabled,
                            onCheckedChange = { enabled ->
                                app.setLiquidGlassEnabled(enabled)
                            }
                        )
                    }
                }

                // 2. Dịch màn hình & Tốc độ chụp
                SectionCard(title = "Dịch màn hình & Tốc độ chụp") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        LanguageDropdown(
                            label = "Nguồn",
                            selectedCode = settings.sourceLang,
                            options = SupportedLanguages.sourceOptions,
                            modifier = Modifier.weight(1f),
                            onSelect = { code ->
                                scope.launch { app.settingsRepository.updateSourceLang(code) }
                            }
                        )
                        LanguageDropdown(
                            label = "Đích",
                            selectedCode = settings.targetLang,
                            options = SupportedLanguages.targetOptions,
                            modifier = Modifier.weight(1f),
                            onSelect = { code ->
                                scope.launch { app.settingsRepository.updateTargetLang(code) }
                            }
                        )
                    }

                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Chế độ mặc định khi bấm \"Dịch màn hình\"",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = settings.defaultMode == TranslationMode.FAST_MLKIT,
                            onClick = {
                                scope.launch {
                                    app.settingsRepository.updateDefaultMode(TranslationMode.FAST_MLKIT)
                                }
                            },
                            label = { Text("Nhanh - ML Kit") },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.Translate,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        )
                        FilterChip(
                            selected = settings.defaultMode == TranslationMode.DEEP_GEMINI,
                            onClick = {
                                scope.launch {
                                    app.settingsRepository.updateDefaultMode(TranslationMode.DEEP_GEMINI)
                                }
                            },
                            label = { Text("Sâu - Gemini AI") },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.AutoAwesome,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        )
                    }

                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Độ trễ thu gọn Control Center: ${settings.captureDelayMs} ms (tối ưu HyperOS)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Slider(
                        value = settings.captureDelayMs.toFloat(),
                        onValueChange = { value ->
                            val snapped = ((value / 50f).roundToLong() * 50L).coerceIn(400L, 1500L)
                            scope.launch { app.settingsRepository.updateCaptureDelayMs(snapped) }
                        },
                        valueRange = 400f..1500f,
                        steps = 21
                    )
                }

                // 3. Dịch bàn phím tại chỗ
                SectionCard(title = "Dịch bàn phím tại chỗ (VN ⇄ ZH ⇄ EN)") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Bật dịch bàn phím tại chỗ",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "Đồng bộ với nút \"Dịch bàn phím\" trên Control Center (VN⇄ZH / VN⇄EN / ZH⇄EN). Tắt để không che màn hình.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Switch(
                            checked = settings.chatTranslatorEnabled,
                            onCheckedChange = { enabled ->
                                app.setChatTranslatorEnabled(enabled)
                                if (!enabled) {
                                    ScreenCaptureAccessibilityService.clearChatStateOnDisable()
                                }
                            }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Đọc ngữ cảnh chat khi dịch AI",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "Gửi kèm vài tin nhắn phía trên để AI hiểu xưng hô, size, màu, giá (tắt khi nhắn riêng tư)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Switch(
                            checked = settings.chatContextEnabled,
                            enabled = settings.chatTranslatorEnabled,
                            onCheckedChange = { enabled ->
                                scope.launch {
                                    app.settingsRepository.updateChatContextEnabled(enabled)
                                }
                            }
                        )
                    }
                }

                // 4. Gemini AI API Key & Model
                SectionCard(title = "Gemini AI (Model ${settings.geminiModel})") {
                    Text(
                        text = "Lưu nội bộ bằng Jetpack DataStore. Chế độ [Sâu - Gemini AI] gửi ảnh nén JPEG kèm prompt chuyên dịch Taobao, 得物, Pinduoduo.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    OutlinedTextField(
                        value = geminiModelDraft,
                        onValueChange = { geminiModelDraft = it },
                        label = { Text("Tên model Gemini (tự đổi nếu Google cập nhật)") },
                        placeholder = { Text(DEFAULT_GEMINI_MODEL) },
                        singleLine = true,
                        trailingIcon = {
                            OutlinedButton(
                                onClick = { geminiModelDraft = DEFAULT_GEMINI_MODEL },
                                modifier = Modifier.padding(end = 6.dp),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text("Mặc định", style = MaterialTheme.typography.labelSmall)
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = apiKeyDraft,
                        onValueChange = { apiKeyDraft = it },
                        label = { Text("Dán Gemini API Key (AIza...)") },
                        singleLine = true,
                        visualTransformation = if (showApiKey) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            IconButton(onClick = { showApiKey = !showApiKey }) {
                                Icon(
                                    imageVector = if (showApiKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = "Hiện/ẩn key"
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                val cleanModel = geminiModelDraft
                                    .trim()
                                    .removePrefix("models/")
                                    .trim()
                                    .ifEmpty { DEFAULT_GEMINI_MODEL }
                                geminiModelDraft = cleanModel
                                scope.launch {
                                    app.settingsRepository.updateGeminiApiKey(apiKeyDraft)
                                    app.settingsRepository.updateGeminiModel(cleanModel)
                                    Toast.makeText(
                                        context,
                                        "Đã lưu API Key & model $cleanModel",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("Lưu cấu hình")
                        }
                        OutlinedButton(
                            onClick = {
                                apiKeyDraft = ""
                                scope.launch {
                                    app.settingsRepository.updateGeminiApiKey("")
                                    Toast.makeText(context, "Đã xóa API Key", Toast.LENGTH_SHORT).show()
                                }
                            },
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("Xóa Key")
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun StatusBannerCard(perms: PermissionSnapshot) {
    val bgColor = if (perms.allCoreReady) Color(0xFF064E3B) else Color(0xFF4C1D24)
    val accent = if (perms.allCoreReady) Color(0xFF34D399) else Color(0xFFFB7185)

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = bgColor),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f))
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = if (perms.allCoreReady) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(30.dp)
            )
            Column {
                Text(
                    text = if (perms.allCoreReady) "Sẵn sàng dịch màn hình" else "Cần cấp đủ quyền cốt lõi",
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
                Text(
                    text = if (perms.allCoreReady) {
                        "Kéo Control Center xuống và bấm \"Dịch nhanh\" ở bất kỳ ứng dụng nào."
                    } else {
                        "Bật Quyền Trợ năng và Hiển thị trên ứng dụng khác ở checklist bên dưới."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFE2E8F0)
                )
            }
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, Color(0xFF23324D))
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
            content()
        }
    }
}

@Composable
private fun PermissionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    granted: Boolean,
    buttonText: String,
    onClick: () -> Unit,
    showStatusBadge: Boolean = true
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (showStatusBadge && granted) Color(0xFF34D399) else MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(22.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Button(
            onClick = onClick,
            shape = RoundedCornerShape(8.dp),
            colors = if (showStatusBadge && granted) {
                ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF1E293B),
                    contentColor = Color(0xFF34D399)
                )
            } else {
                ButtonDefaults.buttonColors()
            }
        ) {
            Text(buttonText, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun LanguageDropdown(
    label: String,
    selectedCode: String,
    options: List<LanguageOption>,
    modifier: Modifier = Modifier,
    onSelect: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedLabel = options.firstOrNull { it.code == selectedCode }?.label ?: selectedCode

    Box(modifier = modifier) {
        OutlinedButton(
            onClick = { expanded = true },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp)
        ) {
            Column(horizontalAlignment = Alignment.Start) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = selectedLabel,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            options.forEach { opt ->
                DropdownMenuItem(
                    text = { Text(opt.label) },
                    onClick = {
                        expanded = false
                        onSelect(opt.code)
                    }
                )
            }
        }
    }
}
