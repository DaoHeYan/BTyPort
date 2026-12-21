using System.Globalization;

namespace BTyPortHelper.App;

internal sealed record HelperText(
    string StatusGroupTitle,
    string StatusPrefixFmt,
    string StatusStarting,
    string StatusListening,
    string StatusRestarting,
    string StatusConnectedFmt,
    string StatusWaitingTrustFmt,
    string StatusWaitingBtOn,
    string StatusBtOnRestarting,
    string StatusWakeRestarting,
    string StatusWaitBtRetryFmt,
    string StatusStartFailedRetryFmt,
    string AutostartCheck,
    string LanguageLabel,
    string LanguageFollowSystem,
    string TrustedDevicesGroup,
    string RemoveSelectedBtn,
    string RefreshBtn,
    string OpenTxtBtn,
    string ViewLogBtn,
    string MinimizeToTrayBtn,
    string ConfirmTitle,
    string ConfirmRemoveTrustFmt,
    string AllowedFileComment,
    string TrayOpenMain,
    string TrayRestartListener,
    string TrayExit,
    string BalloonRestartFailedFmt,
    string BalloonOutdatedAutostart,
    string BalloonStartListenFailed,
    string BalloonTrustedFmt,
    string BalloonTrustedNotSavedFmt,
    string NewDevicePromptTitle,
    string NewDevicePromptBodyFmt,
    string ConnRejectedTitle,
    string ConnRejectedInvalidMacFmt
);

internal static class HelperStrings
{
    public static readonly (string Tag, string Endonym)[] SupportedLanguages =
    [
        ("en", "English"),
        ("zh-TW", "繁體中文"),
        ("zh-CN", "简体中文"),
        ("ja", "日本語"),
        ("ko", "한국어"),
        ("es", "Español"),
        ("fr", "Français"),
        ("de", "Deutsch"),
        ("pt", "Português"),
        ("it", "Italiano"),
        ("ru", "Русский"),
        ("vi", "Tiếng Việt"),
        ("th", "ไทย"),
        ("id", "Bahasa Indonesia"),
    ];

    private static readonly object _gate = new();
    private static string? _cachedTag;

    public static event Action? LanguageChanged;

    /// <summary>使用者儲存的語言標籤；空字串代表「跟隨系統」。</summary>
    public static string GetSavedTag()
    {
        lock (_gate)
        {
            if (_cachedTag != null) return _cachedTag;
            try
            {
                if (File.Exists(Paths.LanguageFile))
                {
                    var raw = File.ReadAllText(Paths.LanguageFile).Trim();
                    _cachedTag = CanonicalizeSupportedTag(raw);
                    return _cachedTag;
                }
            }
            catch { }
            _cachedTag = "";
            return "";
        }
    }

    public static void SetSavedTag(string tag)
    {
        var canonical = string.IsNullOrWhiteSpace(tag) ? "" : CanonicalizeSupportedTag(tag);
        lock (_gate)
        {
            _cachedTag = canonical;
            try
            {
                Directory.CreateDirectory(Paths.AppDataDir);
                if (string.IsNullOrEmpty(canonical))
                {
                    if (File.Exists(Paths.LanguageFile)) File.Delete(Paths.LanguageFile);
                }
                else
                {
                    File.WriteAllText(Paths.LanguageFile, canonical + Environment.NewLine);
                }
            }
            catch (Exception ex)
            {
                Logger.Warn($"儲存語言偏好失敗: {ex.Message}");
            }
        }
        LanguageChanged?.Invoke();
    }

    /// <summary>
    /// 安裝程式以 <c>--init-language=&lt;innoName&gt;</c> 呼叫：僅當使用者尚未設定過語言，
    /// 且安裝時選擇的語言與目前 Windows 系統顯示語言不同時才寫入偏好。
    /// </summary>
    public static void InitFromInstallerName(string innoLanguageName)
    {
        try
        {
            if (File.Exists(Paths.LanguageFile)) return;
            var chosen = MapInnoLanguage(innoLanguageName);
            if (string.IsNullOrEmpty(chosen)) return;
            var systemResolved = ResolveCultureTag(CultureInfo.CurrentUICulture);
            if (!string.Equals(chosen, systemResolved, StringComparison.OrdinalIgnoreCase))
            {
                SetSavedTag(chosen);
            }
        }
        catch { }
    }

    public static string MapInnoLanguage(string innoName) =>
        (innoName ?? "").Trim().ToLowerInvariant() switch
        {
            "english" => "en",
            "chinesetraditional" => "zh-TW",
            "chinesesimplified" => "zh-CN",
            "japanese" => "ja",
            "korean" => "ko",
            "spanish" => "es",
            "french" => "fr",
            "german" => "de",
            "portuguese" or "brazilianportuguese" => "pt",
            "italian" => "it",
            "russian" => "ru",
            "vietnamese" => "vi",
            "thai" => "th",
            "indonesian" => "id",
            _ => CanonicalizeSupportedTag(innoName ?? ""),
        };

    public static string EffectiveTag
    {
        get
        {
            var saved = GetSavedTag();
            return !string.IsNullOrEmpty(saved) ? saved : ResolveCultureTag(CultureInfo.CurrentUICulture);
        }
    }

    public static HelperText Current => ForTag(EffectiveTag);

    public static HelperText ForTag(string tag) =>
        Translations.TryGetValue(CanonicalizeSupportedTag(tag), out var text) ? text : Translations["en"];

    internal static string ResolveCultureTag(CultureInfo culture) =>
        ResolveTagString(culture.Name);

    internal static string ResolveTagString(string bcp47Tag)
    {
        var matched = CanonicalizeSupportedTag(bcp47Tag);
        return string.IsNullOrEmpty(matched) ? "en" : matched;
    }

    internal static string CanonicalizeSupportedTag(string rawTag)
    {
        if (string.IsNullOrWhiteSpace(rawTag)) return "";
        var normalized = rawTag.Trim().Replace('_', '-');
        foreach (var (tag, _) in SupportedLanguages)
        {
            if (string.Equals(tag, normalized, StringComparison.OrdinalIgnoreCase))
                return tag;
        }

        var parts = normalized.Split('-', StringSplitOptions.RemoveEmptyEntries);
        if (parts.Length == 0) return "";
        var lang = parts[0].ToLowerInvariant() switch
        {
            "in" => "id",
            var l => l,
        };

        if (lang == "zh")
        {
            bool hasHans = false, hasHant = false;
            string region = "";
            for (int i = 1; i < parts.Length; i++)
            {
                var p = parts[i];
                if (p.Equals("Hans", StringComparison.OrdinalIgnoreCase) || p.Equals("CHS", StringComparison.OrdinalIgnoreCase))
                    hasHans = true;
                else if (p.Equals("Hant", StringComparison.OrdinalIgnoreCase) || p.Equals("CHT", StringComparison.OrdinalIgnoreCase))
                    hasHant = true;
                else if (p.Length == 2 || p.Length == 3)
                    region = p.ToUpperInvariant();
            }
            bool simplified = hasHans || (!hasHant && region is "CN" or "SG" or "MY");
            return simplified ? "zh-CN" : "zh-TW";
        }

        foreach (var (tag, _) in SupportedLanguages)
        {
            var supportedLang = tag.Split('-')[0].ToLowerInvariant();
            if (supportedLang == lang) return tag;
        }
        return "";
    }

    private static readonly Dictionary<string, HelperText> Translations = new(StringComparer.OrdinalIgnoreCase)
    {
        ["en"] = new(
            StatusGroupTitle: "Status",
            StatusPrefixFmt: "Status: {0}",
            StatusStarting: "Starting…",
            StatusListening: "Listening",
            StatusRestarting: "Restarting…",
            StatusConnectedFmt: "Connected: {0}",
            StatusWaitingTrustFmt: "Awaiting trust: {0}",
            StatusWaitingBtOn: "Waiting for Bluetooth to turn on",
            StatusBtOnRestarting: "Bluetooth turned on, restarting listener…",
            StatusWakeRestarting: "Resumed from sleep, restarting listener…",
            StatusWaitBtRetryFmt: "Waiting for Bluetooth, retrying in {0}s (#{1})",
            StatusStartFailedRetryFmt: "Start failed, retrying in {0}s (#{1})",
            AutostartCheck: "Start automatically when I sign in",
            LanguageLabel: "Language:",
            LanguageFollowSystem: "Follow Windows",
            TrustedDevicesGroup: "Trusted devices",
            RemoveSelectedBtn: "Remove selected",
            RefreshBtn: "Refresh",
            OpenTxtBtn: "Open txt",
            ViewLogBtn: "View log",
            MinimizeToTrayBtn: "Minimize to tray",
            ConfirmTitle: "Confirm",
            ConfirmRemoveTrustFmt: "Remove trusted device {0}?",
            AllowedFileComment: "# One Bluetooth MAC per line without separators (example: AABBCCDDEEFF)",
            TrayOpenMain: "Open main window",
            TrayRestartListener: "Restart listener",
            TrayExit: "Exit",
            BalloonRestartFailedFmt: "Failed to restart listener: {0}",
            BalloonOutdatedAutostart: "Sign-in startup uses a legacy task (may stop on battery power). Uncheck and re-check \"Start automatically\" in the main window to update it.",
            BalloonStartListenFailed: "Failed to start listener; retrying automatically (or right-click tray icon → Restart listener).",
            BalloonTrustedFmt: "Trusted {0}",
            BalloonTrustedNotSavedFmt: "Allowed this session, but could not save trust for {0}. You will be asked again next time.",
            NewDevicePromptTitle: "BTyPort Helper - New Device Request",
            NewDevicePromptBodyFmt: "A new Bluetooth device is trying to connect:\n\n    {0}\n\nTrust and allow this device?\n(Auto-rejects in {1} seconds)",
            ConnRejectedTitle: "Connection Rejected",
            ConnRejectedInvalidMacFmt: "Could not read a valid MAC address from the remote device:\n\n{0}\n\nPlease check your Bluetooth pairing."
        ),

        ["zh-TW"] = new(
            StatusGroupTitle: "狀態",
            StatusPrefixFmt: "狀態：{0}",
            StatusStarting: "啟動中…",
            StatusListening: "監聽中",
            StatusRestarting: "重新啟動中…",
            StatusConnectedFmt: "已連線 {0}",
            StatusWaitingTrustFmt: "等待信任 {0}",
            StatusWaitingBtOn: "等待藍牙重新開啟",
            StatusBtOnRestarting: "藍牙已開啟，重新啟動監聽…",
            StatusWakeRestarting: "喚醒後重新啟動監聽…",
            StatusWaitBtRetryFmt: "等待藍牙就緒，{0}s 後重試 (#{1})",
            StatusStartFailedRetryFmt: "啟動失敗，{0}s 後重試 (#{1})",
            AutostartCheck: "開機自動啟動",
            LanguageLabel: "語言 (Language)：",
            LanguageFollowSystem: "跟隨系統",
            TrustedDevicesGroup: "信任的裝置",
            RemoveSelectedBtn: "移除選取",
            RefreshBtn: "重新整理",
            OpenTxtBtn: "開啟 txt",
            ViewLogBtn: "查看記錄",
            MinimizeToTrayBtn: "最小化到系統匣",
            ConfirmTitle: "確認",
            ConfirmRemoveTrustFmt: "確定移除信任 {0}？",
            AllowedFileComment: "# 一行一個 MAC，不含分隔符號（範例 AABBCCDDEEFF）",
            TrayOpenMain: "開啟主視窗",
            TrayRestartListener: "重新啟動監聽",
            TrayExit: "結束",
            BalloonRestartFailedFmt: "重啟監聽失敗：{0}",
            BalloonOutdatedAutostart: "開機自啟設定為舊版（拔除電源時可能被系統關閉）。請在主視窗取消再重新勾選「開機自動啟動」。",
            BalloonStartListenFailed: "啟動監聽失敗，將自動重試（也可右鍵系統匣圖示 → 重新啟動監聽）。",
            BalloonTrustedFmt: "已信任 {0}",
            BalloonTrustedNotSavedFmt: "已允許本次連線，但無法儲存 {0} 的信任設定；下次連線會再詢問。",
            NewDevicePromptTitle: "BTyPort Helper - 新裝置請求",
            NewDevicePromptBodyFmt: "偵測到新的藍牙裝置嘗試連線：\n\n    {0}\n\n是否信任並允許此裝置連入？\n（{1} 秒未回應將自動拒絕）",
            ConnRejectedTitle: "連線被拒絕",
            ConnRejectedInvalidMacFmt: "無法從遠端取得有效的 MAC 位址：\n\n{0}\n\n請確認藍牙配對狀態。"
        ),

        ["zh-CN"] = new(
            StatusGroupTitle: "状态",
            StatusPrefixFmt: "状态：{0}",
            StatusStarting: "启动中…",
            StatusListening: "监听中",
            StatusRestarting: "正在重启…",
            StatusConnectedFmt: "已连接 {0}",
            StatusWaitingTrustFmt: "等待信任 {0}",
            StatusWaitingBtOn: "等待蓝牙重新开启",
            StatusBtOnRestarting: "蓝牙已开启，正在重启监听…",
            StatusWakeRestarting: "唤醒后正在重启监听…",
            StatusWaitBtRetryFmt: "等待蓝牙就绪，{0}s 后重试 (#{1})",
            StatusStartFailedRetryFmt: "启动失败，{0}s 后重试 (#{1})",
            AutostartCheck: "开机自动启动",
            LanguageLabel: "语言 (Language)：",
            LanguageFollowSystem: "跟随系统",
            TrustedDevicesGroup: "信任的设备",
            RemoveSelectedBtn: "移除所选",
            RefreshBtn: "刷新",
            OpenTxtBtn: "打开 txt",
            ViewLogBtn: "查看日志",
            MinimizeToTrayBtn: "最小化到托盘",
            ConfirmTitle: "确认",
            ConfirmRemoveTrustFmt: "确定移除对 {0} 的信任吗？",
            AllowedFileComment: "# 每行一个 MAC，不含分隔符（示例 AABBCCDDEEFF）",
            TrayOpenMain: "打开主窗口",
            TrayRestartListener: "重新启动监听",
            TrayExit: "退出",
            BalloonRestartFailedFmt: "重启监听失败：{0}",
            BalloonOutdatedAutostart: "开机自启配置为旧版（使用电池时可能被系统关闭）。请在主窗口取消并重新勾选「开机自动启动」。",
            BalloonStartListenFailed: "启动监听失败，将自动重试（也可右键托盘图标 → 重新启动监听）。",
            BalloonTrustedFmt: "已信任 {0}",
            BalloonTrustedNotSavedFmt: "已允许本次连接，但无法保存 {0} 的信任设置；下次连接会再次询问。",
            NewDevicePromptTitle: "BTyPort Helper - 新设备请求",
            NewDevicePromptBodyFmt: "检测到新的蓝牙设备尝试连接：\n\n    {0}\n\n是否信任并允许此设备连入？\n（{1} 秒未响应将自动拒绝）",
            ConnRejectedTitle: "连接被拒绝",
            ConnRejectedInvalidMacFmt: "无法从远端获取有效的 MAC 地址：\n\n{0}\n\n请确认蓝牙配对状态。"
        ),

        ["ja"] = new(
            StatusGroupTitle: "状態",
            StatusPrefixFmt: "状態: {0}",
            StatusStarting: "起動中…",
            StatusListening: "待機中",
            StatusRestarting: "再起動中…",
            StatusConnectedFmt: "接続済み: {0}",
            StatusWaitingTrustFmt: "承認待ち: {0}",
            StatusWaitingBtOn: "Bluetooth がオンになるのを待機中",
            StatusBtOnRestarting: "Bluetooth がオンになりました。待機を再開しています…",
            StatusWakeRestarting: "スリープ復帰後に待機を再開しています…",
            StatusWaitBtRetryFmt: "Bluetooth の準備待ち。{0}秒後に再試行 (#{1})",
            StatusStartFailedRetryFmt: "起動失敗。{0}秒後に再試行 (#{1})",
            AutostartCheck: "サインイン時に自動起動",
            LanguageLabel: "言語 (Language):",
            LanguageFollowSystem: "システムに従う",
            TrustedDevicesGroup: "信頼済みデバイス",
            RemoveSelectedBtn: "選択を削除",
            RefreshBtn: "更新",
            OpenTxtBtn: "txt を開く",
            ViewLogBtn: "ログを表示",
            MinimizeToTrayBtn: "トレイに最小化",
            ConfirmTitle: "確認",
            ConfirmRemoveTrustFmt: "{0} の信頼を解除しますか？",
            AllowedFileComment: "# 1行に1つの MAC アドレス（区切り文字なし、例: AABBCCDDEEFF）",
            TrayOpenMain: "メイン画面を開く",
            TrayRestartListener: "待機を再起動",
            TrayExit: "終了",
            BalloonRestartFailedFmt: "待機の再起動に失敗しました: {0}",
            BalloonOutdatedAutostart: "自動起動の設定が旧形式です（バッテリー駆動時に終了する場合があります）。メイン画面で「サインイン時に自動起動」を一度オフにして再度オンにしてください。",
            BalloonStartListenFailed: "待機の開始に失敗しました。自動で再試行します（トレイアイコンを右クリック →「待機を再起動」でも実行可能）。",
            BalloonTrustedFmt: "{0} を信頼しました",
            BalloonTrustedNotSavedFmt: "今回の接続を許可しましたが、{0} の設定を保存できませんでした。次回も確認が表示されます。",
            NewDevicePromptTitle: "BTyPort Helper - 新しいデバイスの接続要求",
            NewDevicePromptBodyFmt: "新しい Bluetooth デバイスが接続を試みています:\n\n    {0}\n\nこのデバイスを信頼して接続を許可しますか？\n（{1} 秒以内に応答がない場合は拒否します）",
            ConnRejectedTitle: "接続を拒否しました",
            ConnRejectedInvalidMacFmt: "接続元から有効な MAC アドレスを取得できませんでした:\n\n{0}\n\nBluetooth のペアリング状態を確認してください。"
        ),

        ["ko"] = new(
            StatusGroupTitle: "상태",
            StatusPrefixFmt: "상태: {0}",
            StatusStarting: "시작 중…",
            StatusListening: "대기 중",
            StatusRestarting: "다시 시작하는 중…",
            StatusConnectedFmt: "연결됨: {0}",
            StatusWaitingTrustFmt: "신뢰 확인 대기: {0}",
            StatusWaitingBtOn: "블루투스가 켜지기를 기다리는 중",
            StatusBtOnRestarting: "블루투스 켜짐, 수신 다시 시작 중…",
            StatusWakeRestarting: "절전 해제 후 수신 다시 시작 중…",
            StatusWaitBtRetryFmt: "블루투스 준비 대기 중, {0}초 후 재시도 (#{1})",
            StatusStartFailedRetryFmt: "시작 실패, {0}초 후 재시도 (#{1})",
            AutostartCheck: "로그인 시 자동 시작",
            LanguageLabel: "언어 (Language):",
            LanguageFollowSystem: "시스템 따름",
            TrustedDevicesGroup: "신뢰하는 기기",
            RemoveSelectedBtn: "선택 제거",
            RefreshBtn: "새로 고침",
            OpenTxtBtn: "txt 열기",
            ViewLogBtn: "로그 보기",
            MinimizeToTrayBtn: "트레이로 최소화",
            ConfirmTitle: "확인",
            ConfirmRemoveTrustFmt: "{0} 기기의 신뢰를 해제하시겠습니까?",
            AllowedFileComment: "# 한 줄에 MAC 주소 하나씩 구분자 없이 입력 (예: AABBCCDDEEFF)",
            TrayOpenMain: "메인 창 열기",
            TrayRestartListener: "수신 다시 시작",
            TrayExit: "종료",
            BalloonRestartFailedFmt: "수신 다시 시작 실패: {0}",
            BalloonOutdatedAutostart: "자동 시작 작업이 구버전입니다(배터리 사용 시 종료될 수 있음). 메인 창에서 '로그인 시 자동 시작'을 껐다가 다시 켜 주세요.",
            BalloonStartListenFailed: "수신 시작에 실패하여 자동으로 재시도합니다(트레이 아이콘 우클릭 → 수신 다시 시작으로 수동 실행 가능).",
            BalloonTrustedFmt: "{0} 기기를 신뢰함",
            BalloonTrustedNotSavedFmt: "이번 연결은 허용했지만 {0} 신뢰 설정을 저장하지 못했습니다. 다음 연결 시 다시 묻습니다.",
            NewDevicePromptTitle: "BTyPort Helper - 새 기기 연결 요청",
            NewDevicePromptBodyFmt: "새 블루투스 기기가 연결을 시도하고 있습니다:\n\n    {0}\n\n이 기기를 신뢰하고 연결을 허용하시겠습니까?\n({1}초 내 응답이 없으면 자동 거부됩니다)",
            ConnRejectedTitle: "연결 거부됨",
            ConnRejectedInvalidMacFmt: "원격 기기에서 유효한 MAC 주소를 읽을 수 없습니다:\n\n{0}\n\n블루투스 페어링 상태를 확인하세요."
        ),

        ["es"] = new(
            StatusGroupTitle: "Estado",
            StatusPrefixFmt: "Estado: {0}",
            StatusStarting: "Iniciando…",
            StatusListening: "Escuchando",
            StatusRestarting: "Reiniciando…",
            StatusConnectedFmt: "Conectado: {0}",
            StatusWaitingTrustFmt: "Esperando autorización: {0}",
            StatusWaitingBtOn: "Esperando a que se active el Bluetooth",
            StatusBtOnRestarting: "Bluetooth activado, reiniciando escucha…",
            StatusWakeRestarting: "Reanudado tras suspensión, reiniciando escucha…",
            StatusWaitBtRetryFmt: "Esperando Bluetooth, reintento en {0} s (#{1})",
            StatusStartFailedRetryFmt: "Error al iniciar, reintento en {0} s (#{1})",
            AutostartCheck: "Iniciar automáticamente al iniciar sesión",
            LanguageLabel: "Idioma (Language):",
            LanguageFollowSystem: "Seguir el sistema",
            TrustedDevicesGroup: "Dispositivos de confianza",
            RemoveSelectedBtn: "Quitar selección",
            RefreshBtn: "Actualizar",
            OpenTxtBtn: "Abrir txt",
            ViewLogBtn: "Ver registro",
            MinimizeToTrayBtn: "Minimizar a bandeja",
            ConfirmTitle: "Confirmar",
            ConfirmRemoveTrustFmt: "¿Quitar la confianza del dispositivo {0}?",
            AllowedFileComment: "# Una dirección MAC por línea sin separadores (ejemplo: AABBCCDDEEFF)",
            TrayOpenMain: "Abrir ventana principal",
            TrayRestartListener: "Reiniciar escucha",
            TrayExit: "Salir",
            BalloonRestartFailedFmt: "Error al reiniciar la escucha: {0}",
            BalloonOutdatedAutostart: "La tarea de inicio automático es antigua (puede detenerse al usar batería). Desmarca y vuelve a marcar «Iniciar automáticamente» en la ventana principal.",
            BalloonStartListenFailed: "No se pudo iniciar la escucha; se reintentará automáticamente (o clic derecho en el icono → Reiniciar escucha).",
            BalloonTrustedFmt: "Dispositivo autorizado: {0}",
            BalloonTrustedNotSavedFmt: "Se permitió esta sesión, pero no se pudo guardar {0}; se volverá a preguntar la próxima vez.",
            NewDevicePromptTitle: "BTyPort Helper - Solicitud de dispositivo nuevo",
            NewDevicePromptBodyFmt: "Un nuevo dispositivo Bluetooth intenta conectarse:\n\n    {0}\n\n¿Confiar y permitir la conexión de este dispositivo?\n(Se rechazará automáticamente en {1} segundos)",
            ConnRejectedTitle: "Conexión rechazada",
            ConnRejectedInvalidMacFmt: "No se pudo obtener una dirección MAC válida del dispositivo remoto:\n\n{0}\n\nRevisa el emparejamiento Bluetooth."
        ),

        ["fr"] = new(
            StatusGroupTitle: "État",
            StatusPrefixFmt: "État : {0}",
            StatusStarting: "Démarrage…",
            StatusListening: "En écoute",
            StatusRestarting: "Redémarrage…",
            StatusConnectedFmt: "Connecté : {0}",
            StatusWaitingTrustFmt: "En attente d'approbation : {0}",
            StatusWaitingBtOn: "En attente de l'activation du Bluetooth",
            StatusBtOnRestarting: "Bluetooth activé, redémarrage de l'écoute…",
            StatusWakeRestarting: "Sortie de veille, redémarrage de l'écoute…",
            StatusWaitBtRetryFmt: "En attente du Bluetooth, nouvel essai dans {0} s (#{1})",
            StatusStartFailedRetryFmt: "Échec du démarrage, nouvel essai dans {0} s (#{1})",
            AutostartCheck: "Lancer automatiquement à l'ouverture de session",
            LanguageLabel: "Langue (Language) :",
            LanguageFollowSystem: "Suivre le système",
            TrustedDevicesGroup: "Appareils de confiance",
            RemoveSelectedBtn: "Supprimer",
            RefreshBtn: "Actualiser",
            OpenTxtBtn: "Ouvrir txt",
            ViewLogBtn: "Voir le journal",
            MinimizeToTrayBtn: "Réduire en icône",
            ConfirmTitle: "Confirmer",
            ConfirmRemoveTrustFmt: "Retirer l'appareil de confiance {0} ?",
            AllowedFileComment: "# Une adresse MAC par ligne sans séparateur (exemple : AABBCCDDEEFF)",
            TrayOpenMain: "Ouvrir la fenêtre principale",
            TrayRestartListener: "Redémarrer l'écoute",
            TrayExit: "Quitter",
            BalloonRestartFailedFmt: "Échec du redémarrage de l'écoute : {0}",
            BalloonOutdatedAutostart: "La tâche de démarrage automatique est obsolète (peut s'arrêter sur batterie). Décochez puis recochez « Lancer automatiquement » dans la fenêtre principale.",
            BalloonStartListenFailed: "Impossible de démarrer l'écoute ; nouvel essai automatique (ou clic droit sur l'icône → Redémarrer l'écoute).",
            BalloonTrustedFmt: "Appareil approuvé : {0}",
            BalloonTrustedNotSavedFmt: "Connexion autorisée pour cette session, mais impossible d'enregistrer {0} ; une confirmation sera redemandée.",
            NewDevicePromptTitle: "BTyPort Helper - Nouvel appareil",
            NewDevicePromptBodyFmt: "Un nouvel appareil Bluetooth tente de se connecter :\n\n    {0}\n\nFaire confiance à cet appareil et l'autoriser ?\n(Refus automatique dans {1} secondes)",
            ConnRejectedTitle: "Connexion refusée",
            ConnRejectedInvalidMacFmt: "Impossible de lire une adresse MAC valide depuis l'appareil distant :\n\n{0}\n\nVérifiez l'association Bluetooth."
        ),

        ["de"] = new(
            StatusGroupTitle: "Status",
            StatusPrefixFmt: "Status: {0}",
            StatusStarting: "Wird gestartet…",
            StatusListening: "Empfangsbereit",
            StatusRestarting: "Wird neu gestartet…",
            StatusConnectedFmt: "Verbunden: {0}",
            StatusWaitingTrustFmt: "Warte auf Bestätigung: {0}",
            StatusWaitingBtOn: "Warte auf Aktivierung von Bluetooth",
            StatusBtOnRestarting: "Bluetooth aktiviert, Dienst startet neu…",
            StatusWakeRestarting: "Aufgewacht, Dienst startet neu…",
            StatusWaitBtRetryFmt: "Warte auf Bluetooth, neuer Versuch in {0} s (#{1})",
            StatusStartFailedRetryFmt: "Start fehlgeschlagen, neuer Versuch in {0} s (#{1})",
            AutostartCheck: "Beim Anmelden automatisch starten",
            LanguageLabel: "Sprache (Language):",
            LanguageFollowSystem: "System folgen",
            TrustedDevicesGroup: "Vertrauenswürdige Geräte",
            RemoveSelectedBtn: "Entfernen",
            RefreshBtn: "Aktualisieren",
            OpenTxtBtn: "txt öffnen",
            ViewLogBtn: "Protokoll",
            MinimizeToTrayBtn: "In Tray minimieren",
            ConfirmTitle: "Bestätigen",
            ConfirmRemoveTrustFmt: "Vertrauen für Gerät {0} entfernen?",
            AllowedFileComment: "# Eine Bluetooth-MAC pro Zeile ohne Trennzeichen (Beispiel: AABBCCDDEEFF)",
            TrayOpenMain: "Hauptfenster öffnen",
            TrayRestartListener: "Empfang neu starten",
            TrayExit: "Beenden",
            BalloonRestartFailedFmt: "Neustart fehlgeschlagen: {0}",
            BalloonOutdatedAutostart: "Die Autostart-Aufgabe ist veraltet (kann im Akkubetrieb enden). Bitte im Hauptfenster „Automatisch starten“ aus- und wieder einschalten.",
            BalloonStartListenFailed: "Start fehlgeschlagen; automatischer Neuversuch läuft (oder Rechtsklick auf Tray-Symbol → Empfang neu starten).",
            BalloonTrustedFmt: "{0} als vertrauenswürdig gespeichert",
            BalloonTrustedNotSavedFmt: "Für diese Sitzung erlaubt, aber {0} konnte nicht gespeichert werden. Beim nächsten Mal wird erneut gefragt.",
            NewDevicePromptTitle: "BTyPort Helper - Neues Gerät",
            NewDevicePromptBodyFmt: "Ein neues Bluetooth-Gerät möchte sich verbinden:\n\n    {0}\n\nDiesem Gerät vertrauen und Verbindung zulassen?\n(Automatische Ablehnung in {1} Sekunden)",
            ConnRejectedTitle: "Verbindung abgelehnt",
            ConnRejectedInvalidMacFmt: "Keine gültige MAC-Adresse vom Gerät erhalten:\n\n{0}\n\nBitte prüfe die Bluetooth-Kopplung."
        ),

        ["pt"] = new(
            StatusGroupTitle: "Status",
            StatusPrefixFmt: "Status: {0}",
            StatusStarting: "Iniciando…",
            StatusListening: "Escutando",
            StatusRestarting: "Reiniciando…",
            StatusConnectedFmt: "Conectado: {0}",
            StatusWaitingTrustFmt: "Aguardando aprovação: {0}",
            StatusWaitingBtOn: "Aguardando ativação do Bluetooth",
            StatusBtOnRestarting: "Bluetooth ativado, reiniciando escuta…",
            StatusWakeRestarting: "Retornou da suspensão, reiniciando escuta…",
            StatusWaitBtRetryFmt: "Aguardando Bluetooth, nova tentativa em {0}s (#{1})",
            StatusStartFailedRetryFmt: "Falha ao iniciar, nova tentativa em {0}s (#{1})",
            AutostartCheck: "Iniciar automaticamente ao entrar no Windows",
            LanguageLabel: "Idioma (Language):",
            LanguageFollowSystem: "Seguir o sistema",
            TrustedDevicesGroup: "Dispositivos confiáveis",
            RemoveSelectedBtn: "Remover seleção",
            RefreshBtn: "Atualizar",
            OpenTxtBtn: "Abrir txt",
            ViewLogBtn: "Ver registro",
            MinimizeToTrayBtn: "Minimizar na bandeja",
            ConfirmTitle: "Confirmar",
            ConfirmRemoveTrustFmt: "Remover a confiança do dispositivo {0}?",
            AllowedFileComment: "# Um endereço MAC por linha sem separadores (exemplo: AABBCCDDEEFF)",
            TrayOpenMain: "Abrir janela principal",
            TrayRestartListener: "Reiniciar escuta",
            TrayExit: "Sair",
            BalloonRestartFailedFmt: "Falha ao reiniciar escuta: {0}",
            BalloonOutdatedAutostart: "A tarefa de início automático é antiga (pode parar na bateria). Desmarque e marque novamente \"Iniciar automaticamente\" na janela principal.",
            BalloonStartListenFailed: "Falha ao iniciar a escuta; tentando novamente (ou clique com o botão direito no ícone → Reiniciar escuta).",
            BalloonTrustedFmt: "Dispositivo confiável: {0}",
            BalloonTrustedNotSavedFmt: "Permitido nesta sessão, mas não foi possível salvar {0}; será solicitado novamente na próxima vez.",
            NewDevicePromptTitle: "BTyPort Helper - Novo dispositivo",
            NewDevicePromptBodyFmt: "Um novo dispositivo Bluetooth está tentando conectar:\n\n    {0}\n\nConfiar e permitir este dispositivo?\n(Rejeição automática em {1} segundos)",
            ConnRejectedTitle: "Conexão recusada",
            ConnRejectedInvalidMacFmt: "Não foi possível ler um endereço MAC válido do dispositivo remoto:\n\n{0}\n\nVerifique o emparelhamento Bluetooth."
        ),

        ["it"] = new(
            StatusGroupTitle: "Stato",
            StatusPrefixFmt: "Stato: {0}",
            StatusStarting: "Avvio…",
            StatusListening: "In ascolto",
            StatusRestarting: "Riavvio…",
            StatusConnectedFmt: "Connesso: {0}",
            StatusWaitingTrustFmt: "In attesa di conferma: {0}",
            StatusWaitingBtOn: "In attesa dell'attivazione del Bluetooth",
            StatusBtOnRestarting: "Bluetooth attivato, riavvio ascolto…",
            StatusWakeRestarting: "Ripresa dalla sospensione, riavvio ascolto…",
            StatusWaitBtRetryFmt: "In attesa del Bluetooth, nuovo tentativo tra {0} s (#{1})",
            StatusStartFailedRetryFmt: "Avvio non riuscito, nuovo tentativo tra {0} s (#{1})",
            AutostartCheck: "Avvia automaticamente all'accesso",
            LanguageLabel: "Lingua (Language):",
            LanguageFollowSystem: "Segui il sistema",
            TrustedDevicesGroup: "Dispositivi attendibili",
            RemoveSelectedBtn: "Rimuovi selezione",
            RefreshBtn: "Aggiorna",
            OpenTxtBtn: "Apri txt",
            ViewLogBtn: "Mostra log",
            MinimizeToTrayBtn: "Riduci nell'area di notifica",
            ConfirmTitle: "Conferma",
            ConfirmRemoveTrustFmt: "Rimuovere l'autorizzazione per {0}?",
            AllowedFileComment: "# Un indirizzo MAC per riga senza separatori (esempio: AABBCCDDEEFF)",
            TrayOpenMain: "Apri finestra principale",
            TrayRestartListener: "Riavvia ascolto",
            TrayExit: "Esci",
            BalloonRestartFailedFmt: "Impossibile riavviare l'ascolto: {0}",
            BalloonOutdatedAutostart: "L'attività di avvio automatico è obsoleta (può interrompersi a batteria). Deseleziona e riseleziona «Avvia automaticamente» nella finestra principale.",
            BalloonStartListenFailed: "Avvio ascolto non riuscito; nuovo tentativo automatico (oppure clic destro sull'icona → Riavvia ascolto).",
            BalloonTrustedFmt: "Dispositivo autorizzato: {0}",
            BalloonTrustedNotSavedFmt: "Consentito per questa sessione, ma impossibile salvare {0}; verrà richiesto di nuovo.",
            NewDevicePromptTitle: "BTyPort Helper - Nuovo dispositivo",
            NewDevicePromptBodyFmt: "Un nuovo dispositivo Bluetooth sta tentando di connettersi:\n\n    {0}\n\nAutorizzare questo dispositivo?\n(Rifiuto automatico tra {1} secondi)",
            ConnRejectedTitle: "Connessione rifiutata",
            ConnRejectedInvalidMacFmt: "Impossibile leggere un indirizzo MAC valido dal dispositivo remoto:\n\n{0}\n\nControlla l'associazione Bluetooth."
        ),

        ["ru"] = new(
            StatusGroupTitle: "Состояние",
            StatusPrefixFmt: "Состояние: {0}",
            StatusStarting: "Запуск…",
            StatusListening: "Ожидание подключения",
            StatusRestarting: "Перезапуск…",
            StatusConnectedFmt: "Подключено: {0}",
            StatusWaitingTrustFmt: "Ожидание подтверждения: {0}",
            StatusWaitingBtOn: "Ожидание включения Bluetooth",
            StatusBtOnRestarting: "Bluetooth включён, перезапуск приёма…",
            StatusWakeRestarting: "Выход из сна, перезапуск приёма…",
            StatusWaitBtRetryFmt: "Ожидание Bluetooth, повтор через {0} с (#{1})",
            StatusStartFailedRetryFmt: "Сбой запуска, повтор через {0} с (#{1})",
            AutostartCheck: "Запускать автоматически при входе в систему",
            LanguageLabel: "Язык (Language):",
            LanguageFollowSystem: "Как в системе",
            TrustedDevicesGroup: "Доверенные устройства",
            RemoveSelectedBtn: "Удалить",
            RefreshBtn: "Обновить",
            OpenTxtBtn: "Открыть txt",
            ViewLogBtn: "Журнал",
            MinimizeToTrayBtn: "Свернуть в трей",
            ConfirmTitle: "Подтверждение",
            ConfirmRemoveTrustFmt: "Удалить доверенное устройство {0}?",
            AllowedFileComment: "# По одному MAC-адресу в строке без разделителей (пример: AABBCCDDEEFF)",
            TrayOpenMain: "Открыть главное окно",
            TrayRestartListener: "Перезапустить приём",
            TrayExit: "Выход",
            BalloonRestartFailedFmt: "Не удалось перезапустить приём: {0}",
            BalloonOutdatedAutostart: "Задача автозапуска устарела (может закрываться при работе от батареи). Снимите и снова установите флажок автозапуска в главном окне.",
            BalloonStartListenFailed: "Не удалось запустить приём; выполняется повтор (или нажмите правой кнопкой по значку → Перезапустить приём).",
            BalloonTrustedFmt: "Устройство добавлено в доверенные: {0}",
            BalloonTrustedNotSavedFmt: "Подключение разрешено на этот сеанс, но не удалось сохранить {0}; при следующем подключении запрос повторится.",
            NewDevicePromptTitle: "BTyPort Helper — Новое устройство",
            NewDevicePromptBodyFmt: "Новое устройство Bluetooth пытается подключиться:\n\n    {0}\n\nДоверять этому устройству и разрешить подключение?\n(Автоматический отказ через {1} с)",
            ConnRejectedTitle: "Подключение отклонено",
            ConnRejectedInvalidMacFmt: "Не удалось получить корректный MAC-адрес удалённого устройства:\n\n{0}\n\nПроверьте сопряжение Bluetooth."
        ),

        ["vi"] = new(
            StatusGroupTitle: "Trạng thái",
            StatusPrefixFmt: "Trạng thái: {0}",
            StatusStarting: "Đang khởi động…",
            StatusListening: "Đang lắng nghe",
            StatusRestarting: "Đang khởi động lại…",
            StatusConnectedFmt: "Đã kết nối: {0}",
            StatusWaitingTrustFmt: "Chờ xác nhận tin cậy: {0}",
            StatusWaitingBtOn: "Đang chờ bật lại Bluetooth",
            StatusBtOnRestarting: "Đã bật Bluetooth, đang khởi động lại lắng nghe…",
            StatusWakeRestarting: "Đã thức dậy, đang khởi động lại lắng nghe…",
            StatusWaitBtRetryFmt: "Chờ Bluetooth sẵn sàng, thử lại sau {0}s (#{1})",
            StatusStartFailedRetryFmt: "Khởi động thất bại, thử lại sau {0}s (#{1})",
            AutostartCheck: "Tự động chạy khi đăng nhập Windows",
            LanguageLabel: "Ngôn ngữ (Language):",
            LanguageFollowSystem: "Theo hệ thống",
            TrustedDevicesGroup: "Thiết bị tin cậy",
            RemoveSelectedBtn: "Xóa mục chọn",
            RefreshBtn: "Làm mới",
            OpenTxtBtn: "Mở file txt",
            ViewLogBtn: "Xem nhật ký",
            MinimizeToTrayBtn: "Thu nhỏ xuống khay",
            ConfirmTitle: "Xác nhận",
            ConfirmRemoveTrustFmt: "Bỏ tin cậy thiết bị {0}?",
            AllowedFileComment: "# Mỗi dòng một địa chỉ MAC không có dấu phân cách (ví dụ: AABBCCDDEEFF)",
            TrayOpenMain: "Mở cửa sổ chính",
            TrayRestartListener: "Khởi động lại lắng nghe",
            TrayExit: "Thoát",
            BalloonRestartFailedFmt: "Khởi động lại lắng nghe thất bại: {0}",
            BalloonOutdatedAutostart: "Tác vụ tự khởi động là bản cũ (có thể bị tắt khi dùng pin). Hãy bỏ chọn rồi chọn lại \"Tự động chạy\" trong cửa sổ chính.",
            BalloonStartListenFailed: "Không thể bắt đầu lắng nghe; sẽ tự thử lại (hoặc nhấp chuột phải vào biểu tượng khay → Khởi động lại lắng nghe).",
            BalloonTrustedFmt: "Đã tin cậy {0}",
            BalloonTrustedNotSavedFmt: "Đã cho phép phiên này nhưng không lưu được {0}; lần sau sẽ hỏi lại.",
            NewDevicePromptTitle: "BTyPort Helper - Yêu cầu từ thiết bị mới",
            NewDevicePromptBodyFmt: "Một thiết bị Bluetooth mới đang muốn kết nối:\n\n    {0}\n\nBạn có tin cậy và cho phép thiết bị này không?\n(Tự động từ chối sau {1} giây)",
            ConnRejectedTitle: "Kết nối bị từ chối",
            ConnRejectedInvalidMacFmt: "Không đọc được địa chỉ MAC hợp lệ từ thiết bị từ xa:\n\n{0}\n\nHãy kiểm tra trạng thái ghép nối Bluetooth."
        ),

        ["th"] = new(
            StatusGroupTitle: "สถานะ",
            StatusPrefixFmt: "สถานะ: {0}",
            StatusStarting: "กำลังเริ่มต้น…",
            StatusListening: "กำลังรอรับการเชื่อมต่อ",
            StatusRestarting: "กำลังเริ่มใหม่…",
            StatusConnectedFmt: "เชื่อมต่อแล้ว: {0}",
            StatusWaitingTrustFmt: "รอยืนยันความเชื่อถือ: {0}",
            StatusWaitingBtOn: "รอการเปิด Bluetooth อีกครั้ง",
            StatusBtOnRestarting: "เปิด Bluetooth แล้ว กำลังเริ่มรอรับใหม่…",
            StatusWakeRestarting: "ตื่นจากโหมดสลีป กำลังเริ่มรอรับใหม่…",
            StatusWaitBtRetryFmt: "รอ Bluetooth พร้อม ลองใหม่ใน {0} วินาที (#{1})",
            StatusStartFailedRetryFmt: "เริ่มไม่สำเร็จ ลองใหม่ใน {0} วินาที (#{1})",
            AutostartCheck: "เปิดอัตโนมัติเมื่อลงชื่อเข้าใช้ Windows",
            LanguageLabel: "ภาษา (Language):",
            LanguageFollowSystem: "ตามระบบ",
            TrustedDevicesGroup: "อุปกรณ์ที่เชื่อถือ",
            RemoveSelectedBtn: "ลบที่เลือก",
            RefreshBtn: "รีเฟรช",
            OpenTxtBtn: "เปิด txt",
            ViewLogBtn: "ดูบันทึก",
            MinimizeToTrayBtn: "ย่อลงถาดระบบ",
            ConfirmTitle: "ยืนยัน",
            ConfirmRemoveTrustFmt: "ยกเลิกความเชื่อถืออุปกรณ์ {0} หรือไม่?",
            AllowedFileComment: "# หนึ่งบรรทัดต่อหนึ่ง MAC โดยไม่มีตัวคั่น (ตัวอย่าง: AABBCCDDEEFF)",
            TrayOpenMain: "เปิดหน้าต่างหลัก",
            TrayRestartListener: "เริ่มรอรับการเชื่อมต่อใหม่",
            TrayExit: "ออก",
            BalloonRestartFailedFmt: "เริ่มรอรับใหม่ล้มเหลว: {0}",
            BalloonOutdatedAutostart: "งานเริ่มอัตโนมัติเป็นรูปแบบเก่า (อาจหยุดทำงานเมื่อใช้แบตเตอรี่) โปรดยกเลิกแล้วทำเครื่องหมาย \"เปิดอัตโนมัติ\" อีกครั้งในหน้าต่างหลัก",
            BalloonStartListenFailed: "เริ่มรอรับไม่สำเร็จ กำลังลองใหม่อัตโนมัติ (หรือคลิกขวาที่ไอคอนถาดระบบ → เริ่มรอรับการเชื่อมต่อใหม่)",
            BalloonTrustedFmt: "เชื่อถือ {0} แล้ว",
            BalloonTrustedNotSavedFmt: "อนุญาตการเชื่อมต่อครั้งนี้แล้ว แต่บันทึก {0} ไม่สำเร็จ ครั้งต่อไปจะถามอีกครั้ง",
            NewDevicePromptTitle: "BTyPort Helper - คำขอจากอุปกรณ์ใหม่",
            NewDevicePromptBodyFmt: "มีอุปกรณ์ Bluetooth ใหม่พยายามเชื่อมต่อ:\n\n    {0}\n\nต้องการเชื่อถือและอนุญาตอุปกรณ์นี้หรือไม่?\n(ปฏิเสธอัตโนมัติหากไม่ตอบภายใน {1} วินาที)",
            ConnRejectedTitle: "ปฏิเสธการเชื่อมต่อ",
            ConnRejectedInvalidMacFmt: "ไม่สามารถอ่านที่อยู่ MAC ที่ถูกต้องจากอุปกรณ์ปลายทาง:\n\n{0}\n\nโปรดตรวจสอบการจับคู่ Bluetooth"
        ),

        ["id"] = new(
            StatusGroupTitle: "Status",
            StatusPrefixFmt: "Status: {0}",
            StatusStarting: "Memulai…",
            StatusListening: "Mendengarkan",
            StatusRestarting: "Memulai ulang…",
            StatusConnectedFmt: "Terhubung: {0}",
            StatusWaitingTrustFmt: "Menunggu persetujuan: {0}",
            StatusWaitingBtOn: "Menunggu Bluetooth dinyalakan kembali",
            StatusBtOnRestarting: "Bluetooth aktif, memulai ulang pendengar…",
            StatusWakeRestarting: "Bangun dari tidur, memulai ulang pendengar…",
            StatusWaitBtRetryFmt: "Menunggu Bluetooth siap, coba lagi dalam {0} dtk (#{1})",
            StatusStartFailedRetryFmt: "Gagal memulai, coba lagi dalam {0} dtk (#{1})",
            AutostartCheck: "Jalankan otomatis saat masuk ke Windows",
            LanguageLabel: "Bahasa (Language):",
            LanguageFollowSystem: "Ikuti sistem",
            TrustedDevicesGroup: "Perangkat tepercaya",
            RemoveSelectedBtn: "Hapus pilihan",
            RefreshBtn: "Muat ulang",
            OpenTxtBtn: "Buka txt",
            ViewLogBtn: "Lihat log",
            MinimizeToTrayBtn: "Minimalkan ke baki",
            ConfirmTitle: "Konfirmasi",
            ConfirmRemoveTrustFmt: "Hapus kepercayaan untuk perangkat {0}?",
            AllowedFileComment: "# Satu alamat MAC per baris tanpa pemisah (contoh: AABBCCDDEEFF)",
            TrayOpenMain: "Buka jendela utama",
            TrayRestartListener: "Mulai ulang pendengar",
            TrayExit: "Keluar",
            BalloonRestartFailedFmt: "Gagal memulai ulang pendengar: {0}",
            BalloonOutdatedAutostart: "Tugas mulai otomatis masih versi lama (dapat berhenti saat memakai baterai). Hapus centang lalu centang kembali \"Jalankan otomatis\" di jendela utama.",
            BalloonStartListenFailed: "Gagal memulai pendengar; mencoba ulang otomatis (atau klik kanan ikon baki → Mulai ulang pendengar).",
            BalloonTrustedFmt: "{0} dipercaya",
            BalloonTrustedNotSavedFmt: "Sesi ini diizinkan, tetapi gagal menyimpan {0}; Anda akan ditanya lagi lain kali.",
            NewDevicePromptTitle: "BTyPort Helper - Permintaan Perangkat Baru",
            NewDevicePromptBodyFmt: "Perangkat Bluetooth baru mencoba terhubung:\n\n    {0}\n\nPercayai dan izinkan perangkat ini?\n(Ditolak otomatis dalam {1} detik)",
            ConnRejectedTitle: "Koneksi Ditolak",
            ConnRejectedInvalidMacFmt: "Tidak dapat membaca alamat MAC yang valid dari perangkat jarak jauh:\n\n{0}\n\nPeriksa penyandingan Bluetooth."
        ),
    };
}
