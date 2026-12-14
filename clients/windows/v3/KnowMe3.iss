; Independent application identity keeps 2.x installed and leaves its data directory untouched.
[Setup]
AppId={{9250F4EB-2EBB-4462-B338-A336503AFA93}
AppName=KnowMe 3
AppVersion=3.0.0
AppPublisher=KnowMe Project
AppPublisherURL=https://github.com/ReappealXy/KnowMe
VersionInfoVersion=3.0.0.0
DefaultDirName={localappdata}\Programs\KnowMe 3
DefaultGroupName=KnowMe 3
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
UninstallDisplayIcon={app}\KnowMe.exe
SetupIconFile=..\assets\app_icon.ico
WizardStyle=modern
WizardImageFile=..\assets\wizard_banner.bmp
WizardSmallImageFile=..\assets\wizard_small.bmp
Compression=lzma2/fast
SolidCompression=yes
OutputDir={#Output}
OutputBaseFilename=KnowMe-Setup-v3.0.0-x64
AppMutex=Local\KnowMeDesktop.SingleInstance,Local\KnowMeWindowsCollectorSingleton
CloseApplications=no
RestartApplications=no
InfoBeforeFile=INSTALL.txt
DisableProgramGroupPage=yes
ChangesAssociations=yes

[Languages]
Name: "chinesesimplified"; MessagesFile: "..\installer\ChineseSimplified.isl"

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"
Name: "protocol"; Description: "使用 KnowMe 3 打开 knowme:// 链接"; Flags: unchecked

[Files]
Source: "{#Stage}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\KnowMe 3"; Filename: "{app}\KnowMe.exe"
Name: "{autodesktop}\KnowMe 3"; Filename: "{app}\KnowMe.exe"; Tasks: desktopicon

[Registry]
Root: HKCU; Subkey: "Software\Classes\knowme"; ValueType: string; ValueName: ""; ValueData: "URL:KnowMe"; Tasks: protocol
Root: HKCU; Subkey: "Software\Classes\knowme"; ValueType: string; ValueName: "URL Protocol"; ValueData: ""; Tasks: protocol
Root: HKCU; Subkey: "Software\Classes\knowme\DefaultIcon"; ValueType: string; ValueName: ""; ValueData: """{app}\KnowMe.exe"",0"; Tasks: protocol
Root: HKCU; Subkey: "Software\Classes\knowme\shell\open\command"; ValueType: string; ValueName: ""; ValueData: """{app}\KnowMe.exe"" ""%1"""; Tasks: protocol

[Run]
Filename: "{app}\KnowMe.exe"; Description: "启动 KnowMe 3"; Flags: nowait postinstall skipifsilent

[Code]
function NextButtonClick(CurPageID: Integer): Boolean;
begin
  Result := True;
  if (CurPageID = wpSelectDir) and FileExists(ExpandConstant('{app}\KnowMe.exe')) and
    not FileExists(ExpandConstant('{app}\companion\KnowMeCompanion.exe')) then
  begin
    MsgBox('此目录已有旧版 KnowMe。请给新版选择独立目录。', mbError, MB_OK);
    Result := False;
  end;
end;
