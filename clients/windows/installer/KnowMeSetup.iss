; =============================================================================
; KnowMe v2.1.0 — Smart Upgrade-Aware Windows x64 Installer (Inno Setup 6)
; Features:
;   - Auto-detects previous installation folder & skips directory prompt on upgrade
;   - Custom Local Cache & Database Directory chooser (auto-remembered on upgrade)
;   - Pure-white seamless Xiaohei Wizard Banner & Icon (zero black corners)
;   - Mandatory Chinese EULA, Desktop/Start Menu shortcuts, Autostart, knowme:// protocol
;   - Graceful pre-install/uninstall shutdown & Explorer icon cache refresh
; =============================================================================

#define MyAppName "KnowMe"
#define MyAppExeName "KnowMe.exe"
#define MyAppVersion "2.1.0"
#define MyAppPublisher "KnowMe Project"
#define MyAppURL "https://github.com/KnowMe"

#ifndef DistDir
  #define DistDir "..\..\..\build_tmp\pyi_dist\KnowMe"
#endif
#ifndef OutputDirPath
  #define OutputDirPath "..\..\..\releases\windows"
#endif

[Setup]
AppId={{8E94A2F1-4D2C-49B8-9A71-3F5D28C10E20}
AppName={#MyAppName}
AppVersion={#MyAppVersion}
AppVerName={#MyAppName} v{#MyAppVersion}
AppPublisher={#MyAppPublisher}
AppPublisherURL={#MyAppURL}
AppSupportURL={#MyAppURL}
AppUpdatesURL={#MyAppURL}
VersionInfoVersion={#MyAppVersion}.0
VersionInfoCompany={#MyAppPublisher}
VersionInfoDescription=KnowMe · 个人全维度数字记忆桌面客户端安装程序
VersionInfoProductName={#MyAppName}
VersionInfoProductVersion={#MyAppVersion}

ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
PrivilegesRequired=lowest
PrivilegesRequiredOverridesAllowed=dialog

DefaultDirName={autopf}\KnowMe
DefaultGroupName={#MyAppName}
UsePreviousAppDir=yes
UsePreviousGroup=no
UsePreviousTasks=yes
UsePreviousPrivileges=yes
DisableDirPage=no
DisableProgramGroupPage=auto
DisableWelcomePage=no
ChangesAssociations=yes

LicenseFile=LICENSE_CN.txt
SetupIconFile=..\assets\app_icon.ico
WizardStyle=modern
WizardImageFile=..\assets\wizard_banner.bmp
WizardSmallImageFile=..\assets\wizard_small.bmp

UninstallDisplayIcon={app}\{#MyAppExeName}
UninstallDisplayName={#MyAppName}

Compression=lzma2/fast
SolidCompression=yes
OutputDir={#OutputDirPath}
OutputBaseFilename=KnowMe-Setup-v{#MyAppVersion}-x64
CloseApplications=no
RestartApplications=no

[Languages]
Name: "chinesesimplified"; MessagesFile: "ChineseSimplified.isl"

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"
Name: "autostart"; Description: "{cm:AutoStartProgram,{#MyAppName}}"; GroupDescription: "{cm:AutoStartProgramGroupDescription}"
Name: "urlprotocol"; Description: "注册 knowme:// 系统级唤醒协议（支持从笔记/网页一键唤起指定日期与视图）"; GroupDescription: "{cm:AutoStartProgramGroupDescription}"

[Files]
Source: "{#DistDir}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs
Source: "..\browser_extension\*"; DestDir: "{app}\browser_extension"; Flags: ignoreversion recursesubdirs createallsubdirs
Source: "LICENSE_CN.txt"; DestDir: "{app}"; Flags: ignoreversion

[InstallDelete]
Type: files; Name: "{autodesktop}\KnowMe 知我.lnk"
Type: filesandordirs; Name: "{userprograms}\KnowMe 知我"
Type: filesandordirs; Name: "{commonprograms}\KnowMe 知我"
Type: files; Name: "{group}\KnowMe 知我.lnk"
Type: files; Name: "{group}\KnowMe 知我 (静默驻留托盘).lnk"
Type: files; Name: "{group}\卸载 KnowMe 知我.lnk"

[Icons]
Name: "{group}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; Comment: "打开 KnowMe"
Name: "{group}\{cm:UninstallProgram,{#MyAppName}}"; Filename: "{uninstallexe}"; Comment: "卸载 KnowMe"
Name: "{autodesktop}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; Tasks: desktopicon; Comment: "打开 KnowMe"

[Registry]
; 持久化记录用户选择的本地缓存与数据库存放路径
Root: HKCU; Subkey: "Software\KnowMe"; ValueType: string; ValueName: "DataDir"; ValueData: "{code:GetSelectedDataDir}"; Flags: uninsdeletekeyifempty

; 开机自动静默启动 (--minimized)
Root: HKCU; Subkey: "Software\Microsoft\Windows\CurrentVersion\Run"; ValueType: string; ValueName: "KnowMeDesktop"; ValueData: """{app}\{#MyAppExeName}"" --minimized"; Flags: uninsdeletevalue; Tasks: autostart

; 注册 knowme:// 自定义 URL 唤醒协议
Root: HKCU; Subkey: "Software\Classes\knowme"; ValueType: string; ValueName: ""; ValueData: "URL:KnowMe Lifelog Protocol"; Flags: uninsdeletekey; Tasks: urlprotocol
Root: HKCU; Subkey: "Software\Classes\knowme"; ValueType: string; ValueName: "URL Protocol"; ValueData: ""; Tasks: urlprotocol
Root: HKCU; Subkey: "Software\Classes\knowme\DefaultIcon"; ValueType: string; ValueName: ""; ValueData: """{app}\{#MyAppExeName}"",0"; Tasks: urlprotocol
Root: HKCU; Subkey: "Software\Classes\knowme\shell\open\command"; ValueType: string; ValueName: ""; ValueData: """{app}\{#MyAppExeName}"" ""%1"""; Tasks: urlprotocol

[Run]
Filename: "{app}\{#MyAppExeName}"; Description: "{cm:LaunchProgram,{#StringChange(MyAppName, '&', '&&')}}"; Flags: nowait postinstall skipifsilent

[UninstallDelete]
Type: files; Name: "{userappdata}\Microsoft\Windows\Start Menu\Programs\Startup\KnowMeCollector.vbs"

[Code]
var
  DataDirPage: TInputDirWizardPage;
  HasExistingDataDir: Boolean;
  IsUpgradeInstall: Boolean;

function DetectExistingInstallPath(): String;
var
  PrevPath: String;
begin
  Result := '';
  if RegQueryStringValue(HKCU, 'Software\Microsoft\Windows\CurrentVersion\Uninstall\{8E94A2F1-4D2C-49B8-9A71-3F5D28C10E20}_is1', 'Inno Setup: App Path', PrevPath) then
    Result := PrevPath
  else if RegQueryStringValue(HKLM, 'Software\Microsoft\Windows\CurrentVersion\Uninstall\{8E94A2F1-4D2C-49B8-9A71-3F5D28C10E20}_is1', 'Inno Setup: App Path', PrevPath) then
    Result := PrevPath;
end;

procedure InitializeWizard();
var
  SavedDataDir: String;
  PrevAppPath: String;
begin
  PrevAppPath := DetectExistingInstallPath();
  IsUpgradeInstall := (PrevAppPath <> '') and DirExists(PrevAppPath);

  HasExistingDataDir := RegQueryStringValue(HKCU, 'Software\KnowMe', 'DataDir', SavedDataDir) and (SavedDataDir <> '');
  if not HasExistingDataDir then
    SavedDataDir := ExpandConstant('{localappdata}\KnowMe');

  if IsUpgradeInstall then
  begin
    WizardForm.DirEdit.Text := PrevAppPath;
    WizardForm.DirEdit.Enabled := False;
    WizardForm.DirBrowseButton.Enabled := False;
    WizardForm.SelectDirBrowseLabel.Caption :=
      '已自动定位您上次的安装目录（升级模式下路径已锁定为只读，直接点击「下一步」即可原位更新；如需更换安装位置请先卸载旧版）。';
  end;

  DataDirPage := CreateInputDirPage(
    wpSelectDir,
    '本地缓存与统计数据存储目录',
    '离线事件队列、统计数据库与软件图标缓存的存放路径',
    '为避免占用系统盘（C 盘）空间，首次安装可指定到任意数据盘文件夹；升级模式下自动锁定继承当前数据目录（进入软件「隐私与设置」页可随时一键无损迁移）。',
    False,
    'KnowMeData'
  );
  DataDirPage.Add('本地缓存与数据库文件夹：');
  DataDirPage.Values[0] := SavedDataDir;

  if IsUpgradeInstall or HasExistingDataDir then
  begin
    DataDirPage.Edits[0].Enabled := False;
    DataDirPage.Buttons[0].Enabled := False;
  end;
end;

function GetSelectedDataDir(Param: String): String;
begin
  if Assigned(DataDirPage) and (DataDirPage.Values[0] <> '') then
    Result := DataDirPage.Values[0]
  else
    Result := ExpandConstant('{localappdata}\KnowMe');
end;

function UpdateReadyMemo(Space, NewLine, MemoUserInfoInfo, MemoDirInfo, MemoTypeInfo, MemoComponentsInfo, MemoGroupInfo, MemoTasksInfo: String): String;
var
  S: String;
begin
  S := '';
  if IsUpgradeInstall then
    S := S + '升级模式：' + NewLine + Space + '已自动识别上次安装位置，将直接原位平滑升级并保留全部个人数据' + NewLine + NewLine;
  if MemoDirInfo <> '' then
    S := S + MemoDirInfo + NewLine + NewLine;
  S := S + '本地缓存与数据库位置：' + NewLine + Space + GetSelectedDataDir('') + NewLine + NewLine;
  if MemoGroupInfo <> '' then
    S := S + MemoGroupInfo + NewLine + NewLine;
  if MemoTasksInfo <> '' then
    S := S + MemoTasksInfo + NewLine + NewLine;
  Result := S;
end;

procedure GracefulStopRunningKnowMe();
var
  ResultCode: Integer;
  PrevAppPath: String;
  ExistingExe: String;
begin
  PrevAppPath := DetectExistingInstallPath();
  if PrevAppPath <> '' then
  begin
    ExistingExe := AddBackslash(PrevAppPath) + 'KnowMe.exe';
    if FileExists(ExistingExe) then
    begin
      Exec(ExistingExe, '--quit', '', SW_HIDE, ewWaitUntilTerminated, ResultCode);
      Sleep(300);
    end;
  end;
  Exec('taskkill.exe', '/F /T /IM KnowMe.exe', '', SW_HIDE, ewWaitUntilTerminated, ResultCode);
  Sleep(300);
end;

function IsWebView2Installed(): Boolean;
var
  Ver: String;
begin
  Result :=
    RegQueryStringValue(HKLM, 'SOFTWARE\WOW6432Node\Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}', 'pv', Ver) or
    RegQueryStringValue(HKLM, 'SOFTWARE\Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}', 'pv', Ver) or
    RegQueryStringValue(HKCU, 'Software\Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}', 'pv', Ver);
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
begin
  GracefulStopRunningKnowMe();
  if not IsWebView2Installed() then
  begin
    MsgBox('提示：未检测到 Microsoft Edge WebView2 运行时。Windows 10/11 通常已自带该组件，若启动窗口空白，请前往微软官网安装 Evergreen WebView2 Runtime。', mbInformation, MB_OK);
  end;
  Result := '';
end;

procedure CurStepChanged(CurStep: TSetupStep);
var
  BootDir: String;
  ChosenDir: String;
  EscapedDir: String;
begin
  if CurStep = ssPostInstall then
  begin
    ChosenDir := GetSelectedDataDir('');
    ForceDirectories(ChosenDir);
    BootDir := ExpandConstant('{localappdata}\KnowMe');
    ForceDirectories(BootDir);
    EscapedDir := ChosenDir;
    StringChangeEx(EscapedDir, '\', '\\', True);
    SaveStringToFile(BootDir + '\bootstrap.json', '{' + #13#10 + '  "data_dir": "' + EscapedDir + '"' + #13#10 + '}', False);
  end;
end;

function InitializeUninstall(): Boolean;
begin
  GracefulStopRunningKnowMe();
  Result := True;
end;

procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
var
  DataDir: String;
  BootDir: String;
  RegRes: Boolean;
begin
  if CurUninstallStep = usUninstall then
  begin
    RegRes := RegDeleteValue(HKCU, 'Software\Microsoft\Windows\CurrentVersion\Run', 'KnowMeDesktop');
    RegRes := RegDeleteKeyIncludingSubkeys(HKCU, 'Software\Classes\knowme');
  end;

  if CurUninstallStep = usPostUninstall then
  begin
    if not RegQueryStringValue(HKCU, 'Software\KnowMe', 'DataDir', DataDir) or (DataDir = '') then
      DataDir := ExpandConstant('{localappdata}\KnowMe');
    BootDir := ExpandConstant('{localappdata}\KnowMe');

    if DirExists(DataDir) or DirExists(BootDir) then
    begin
      if MsgBox('是否同时彻底删除本地保存的历史统计数据库、离线队列与服务器连接凭证（' + DataDir + '）？' + #13#10 + #13#10 +
                '• 点击【否】：保留本地配置与历史统计（推荐，方便升级或重装后免填配置直接恢复）；' + #13#10 +
                '• 点击【是】：彻底抹除本机全部个人配置与缓存数据。',
                mbConfirmation, MB_YESNO or MB_DEFBUTTON2) = IDYES then
      begin
        if DirExists(DataDir) then DelTree(DataDir, True, True, True);
        if DirExists(BootDir) then DelTree(BootDir, True, True, True);
        RegRes := RegDeleteKeyIncludingSubkeys(HKCU, 'Software\KnowMe');
      end;
    end;
  end;
end;
