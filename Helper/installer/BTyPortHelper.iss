#ifndef AppVersion
  #define AppVersion "1.0.0"
#endif
#ifndef PublishDir
  #define PublishDir "..\publish"
#endif
#ifndef OutputDir
  #define OutputDir "..\dist"
#endif

[Setup]
AppId={{61168F70-976D-4079-A99F-1BE10EA9D7C5}
AppName=BTyPort Helper
AppVersion={#AppVersion}
AppPublisher=BTyPort
DefaultDirName={localappdata}\Programs\BTyPort Helper
DefaultGroupName=BTyPort Helper
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0.19041
AppMutex=Local\BTyPortHelper.SingleInstance
CloseApplications=yes
RestartApplications=no
OutputDir={#OutputDir}
OutputBaseFilename=BTyPortHelper-{#AppVersion}-win-x64-setup
SetupIconFile=..\helper.ico
UninstallDisplayIcon={app}\BTyPortHelper.exe
InfoBeforeFile=install-notes.txt
ShowLanguageDialog=yes
Compression=lzma2
SolidCompression=yes
WizardStyle=modern
VersionInfoVersion={#AppVersion}

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"; InfoBeforeFile: "notes\install-notes.en.txt"
Name: "chinesetraditional"; MessagesFile: "compiler:Default.isl,languages\ChineseTraditional.isl"; InfoBeforeFile: "notes\install-notes.zh-TW.txt"
Name: "chinesesimplified"; MessagesFile: "compiler:Default.isl,languages\ChineseSimplified.isl"; InfoBeforeFile: "notes\install-notes.zh-CN.txt"
Name: "japanese"; MessagesFile: "compiler:Languages\Japanese.isl"; InfoBeforeFile: "notes\install-notes.ja.txt"
Name: "korean"; MessagesFile: "compiler:Languages\Korean.isl"; InfoBeforeFile: "notes\install-notes.ko.txt"
Name: "spanish"; MessagesFile: "compiler:Languages\Spanish.isl"; InfoBeforeFile: "notes\install-notes.es.txt"
Name: "french"; MessagesFile: "compiler:Languages\French.isl"; InfoBeforeFile: "notes\install-notes.fr.txt"
Name: "german"; MessagesFile: "compiler:Languages\German.isl"; InfoBeforeFile: "notes\install-notes.de.txt"
Name: "portuguese"; MessagesFile: "compiler:Languages\BrazilianPortuguese.isl"; InfoBeforeFile: "notes\install-notes.pt.txt"
Name: "italian"; MessagesFile: "compiler:Languages\Italian.isl"; InfoBeforeFile: "notes\install-notes.it.txt"
Name: "russian"; MessagesFile: "compiler:Languages\Russian.isl"; InfoBeforeFile: "notes\install-notes.ru.txt"
Name: "vietnamese"; MessagesFile: "compiler:Default.isl,languages\Vietnamese.isl"; InfoBeforeFile: "notes\install-notes.vi.txt"
Name: "thai"; MessagesFile: "compiler:Languages\Thai.isl"; InfoBeforeFile: "notes\install-notes.th.txt"
Name: "indonesian"; MessagesFile: "compiler:Default.isl,languages\Indonesian.isl"; InfoBeforeFile: "notes\install-notes.id.txt"

[CustomMessages]
english.AutoStartTask=Start BTyPort Helper when I sign in
english.ConfiguringAutoStart=Configuring sign-in startup...
chinesetraditional.AutoStartTask=登入 Windows 時自動啟動 BTyPort Helper
chinesetraditional.ConfiguringAutoStart=正在設定登入自動啟動...
chinesesimplified.AutoStartTask=登录 Windows 时自动启动 BTyPort Helper
chinesesimplified.ConfiguringAutoStart=正在配置登录自动启动...
japanese.AutoStartTask=サインイン時に BTyPort Helper を自動起動する
japanese.ConfiguringAutoStart=サインイン時の自動起動を設定しています...
korean.AutoStartTask=로그인할 때 BTyPort Helper 시작
korean.ConfiguringAutoStart=로그인 자동 시작을 설정하는 중...
spanish.AutoStartTask=Iniciar BTyPort Helper al iniciar sesión
spanish.ConfiguringAutoStart=Configurando el inicio automático...
french.AutoStartTask=Lancer BTyPort Helper à l'ouverture de session
french.ConfiguringAutoStart=Configuration du démarrage automatique...
german.AutoStartTask=BTyPort Helper beim Anmelden automatisch starten
german.ConfiguringAutoStart=Autostart bei Anmeldung wird eingerichtet...
portuguese.AutoStartTask=Iniciar o BTyPort Helper ao entrar no Windows
portuguese.ConfiguringAutoStart=Configurando inicialização automática...
italian.AutoStartTask=Avvia BTyPort Helper all'accesso a Windows
italian.ConfiguringAutoStart=Configurazione dell'avvio automatico...
russian.AutoStartTask=Запускать BTyPort Helper при входе в систему
russian.ConfiguringAutoStart=Настройка автозапуска при входе...
vietnamese.AutoStartTask=Tự động chạy BTyPort Helper khi đăng nhập
vietnamese.ConfiguringAutoStart=Đang thiết lập tự khởi động khi đăng nhập...
thai.AutoStartTask=เปิด BTyPort Helper อัตโนมัติเมื่อลงชื่อเข้าใช้
thai.ConfiguringAutoStart=กำลังตั้งค่าการเริ่มทำงานอัตโนมัติ...
indonesian.AutoStartTask=Jalankan BTyPort Helper saat masuk ke Windows
indonesian.ConfiguringAutoStart=Mengonfigurasi mulai otomatis saat masuk...

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; Flags: unchecked
Name: "autostart"; Description: "{cm:AutoStartTask}"; Flags: checkedonce

[Files]
Source: "{#PublishDir}\BTyPortHelper.exe"; DestDir: "{app}"; Flags: ignoreversion
Source: "..\README.md"; DestDir: "{app}"; Flags: ignoreversion
Source: "..\..\LICENSE"; DestDir: "{app}"; Flags: ignoreversion

[Icons]
Name: "{group}\BTyPort Helper"; Filename: "{app}\BTyPortHelper.exe"; WorkingDir: "{app}"
Name: "{group}\{cm:UninstallProgram,BTyPort Helper}"; Filename: "{uninstallexe}"
Name: "{autodesktop}\BTyPort Helper"; Filename: "{app}\BTyPortHelper.exe"; Tasks: desktopicon

[Run]
; Sync explicit interactive installer language selection when user has not set a preference yet.
Filename: "{app}\BTyPortHelper.exe"; Parameters: "--init-language={language}"; Flags: runhidden waituntilterminated skipifsilent
; Helper creates a Task Scheduler logon task itself (no ~10s Startup-folder delay) and
; removes any Startup shortcut left by older installers.
Filename: "{app}\BTyPortHelper.exe"; Parameters: "--enable-autostart"; StatusMsg: "{cm:ConfiguringAutoStart}"; Flags: runhidden waituntilterminated; Tasks: autostart
Filename: "{app}\BTyPortHelper.exe"; Description: "{cm:LaunchProgram,BTyPort Helper}"; Flags: nowait postinstall skipifsilent unchecked

[UninstallRun]
Filename: "{app}\BTyPortHelper.exe"; Parameters: "--uninstall-cleanup"; Flags: runhidden waituntilterminated skipifdoesntexist; RunOnceId: "StartupCleanup"

[Code]
const
  EM_SETLANGOPTIONS = $0478;

function InfoMemoFontForLanguage(const Lang: String): String;
begin
  case Lang of
    'chinesetraditional': Result := 'Microsoft JhengHei';
    'chinesesimplified': Result := 'Microsoft YaHei';
    'japanese': Result := 'Meiryo';
    'korean': Result := 'Malgun Gothic';
    'thai': Result := 'Leelawadee';
  else
    Result := '';
  end;
end;

procedure InitializeWizard;
var
  NotesText, MemoFont: String;
begin
  NotesText := WizardForm.InfoBeforeMemo.Lines.Text;
  { Disable RichEdit IMF_AUTOFONT so mixed Latin/CJK lines keep uniform line metrics and do not clip bottom strokes. }
  SendMessage(WizardForm.InfoBeforeMemo.Handle, EM_SETLANGOPTIONS, 0, 0);
  MemoFont := InfoMemoFontForLanguage(ActiveLanguage);
  if MemoFont <> '' then
    WizardForm.InfoBeforeMemo.Font.Name := MemoFont;
  WizardForm.InfoBeforeMemo.Lines.Text := NotesText;
end;
