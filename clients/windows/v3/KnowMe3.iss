; Preserve the original KnowMe identity and per-user install path on every upgrade.
[Setup]
AppId={{8E94A2F1-4D2C-49B8-9A71-3F5D28C10E20}
AppName=KnowMe
AppVersion=3.0.3
AppPublisher=KnowMe Project
AppPublisherURL=https://github.com/ReappealXy/KnowMe
VersionInfoVersion=3.0.3.0
DefaultDirName={localappdata}\Programs\KnowMe
DefaultGroupName=KnowMe
UsePreviousAppDir=yes
UsePreviousGroup=yes
UsePreviousTasks=yes
DisableDirPage=auto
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
OutputBaseFilename=KnowMe-Setup-v3.0.3-x64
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
Name: "urlprotocol"; Description: "使用 KnowMe 打开 knowme:// 链接"; Flags: unchecked

[Files]
Source: "{#Stage}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\KnowMe"; Filename: "{app}\KnowMe.exe"
Name: "{group}\{cm:UninstallProgram,KnowMe}"; Filename: "{uninstallexe}"
Name: "{autodesktop}\KnowMe"; Filename: "{app}\KnowMe.exe"; Tasks: desktopicon

[Registry]
Root: HKCU; Subkey: "Software\Microsoft\Windows\CurrentVersion\Run"; ValueType: string; ValueName: "KnowMe"; ValueData: """{app}\KnowMe.exe"" --minimized"; Flags: uninsdeletevalue; Check: PreserveStartup
Root: HKCU; Subkey: "Software\Classes\knowme"; ValueType: string; ValueName: ""; ValueData: "URL:KnowMe"; Flags: uninsdeletekey; Tasks: urlprotocol
Root: HKCU; Subkey: "Software\Classes\knowme"; ValueType: string; ValueName: "URL Protocol"; ValueData: ""; Tasks: urlprotocol
Root: HKCU; Subkey: "Software\Classes\knowme\DefaultIcon"; ValueType: string; ValueName: ""; ValueData: """{app}\KnowMe.exe"",0"; Tasks: urlprotocol
Root: HKCU; Subkey: "Software\Classes\knowme\shell\open\command"; ValueType: string; ValueName: ""; ValueData: """{app}\KnowMe.exe"" ""%1"""; Tasks: urlprotocol

[Run]
Filename: "{app}\KnowMe.exe"; Description: "启动 KnowMe"; Flags: nowait postinstall skipifsilent

[Code]
const
  RunKey = 'Software\Microsoft\Windows\CurrentVersion\Run';

function IsKnowMeStartup(const Name: String): Boolean;
var
  Cmd: String;
begin
  Result := RegQueryStringValue(HKCU, RunKey, Name, Cmd) and
    (Pos('knowme.exe', Lowercase(Cmd)) > 0);
end;

function PreserveStartup(): Boolean;
begin
  Result := IsKnowMeStartup('KnowMeDesktop') or IsKnowMeStartup('KnowMe');
end;

procedure CurStepChanged(CurStep: TSetupStep);
begin
  if CurStep = ssPostInstall then
    if IsKnowMeStartup('KnowMe') and IsKnowMeStartup('KnowMeDesktop') then
      RegDeleteValue(HKCU, RunKey, 'KnowMeDesktop');
end;
