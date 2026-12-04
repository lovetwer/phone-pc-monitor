; MonitorX 安装包脚本（Inno Setup 6）
; 编译：安装 Inno Setup 后用 ISCC 编译本文件，或右键 Compile
;   ISCC installer.iss
; 产物：out/MonitorX-Setup-<版本>.exe
; 注意：exe 是 195MB 的自包含单文件，LZMA 压缩后预期 90~110MB（规格 §8 要求 ≤120MB）

#define MyAppName "MonitorX"
#define MyAppVersion "1.0"
#define MyAppExeName "MonitorX.exe"

[Setup]
AppId={{8C1B9A52-6E4A-4B7D-9A11-MONITORXPC01}
AppName={#MyAppName}
AppVersion={#MyAppVersion}
DefaultDirName={autopf}\{#MyAppName}
DefaultGroupName={#MyAppName}
OutputDir=out
OutputBaseFilename=MonitorX-Setup-{#MyAppVersion}
Compression=lzma2/max
SolidCompression=yes
LZMAUseSeparateProcess=yes
LZMANumBlockThreads=4
ArchitecturesInstallIn64BitMode=x64compatible
PrivilegesRequired=admin
; 监控服务要在开机后自动可用，但不用装系统服务 —— 托盘程序 + 计划任务足够
UninstallDisplayIcon={app}\{#MyAppExeName}
SetupIconFile=assets\monitorx.ico
WizardStyle=modern

[Tasks]
Name: "desktopicon"; Description: "创建桌面快捷方式"; GroupDescription: "附加："
Name: "autostart"; Description: "开机自动启动 MonitorX（推荐）"; GroupDescription: "附加："; Flags: checkedonce

[Files]
; 发布产物直接落在 out/ 下（dotnet publish -o out），没有中间的 publish 目录
Source: "out\MonitorX.exe"; DestDir: "{app}"; Flags: ignoreversion
Source: "out\web\*"; DestDir: "{app}\web"; Flags: ignoreversion recursesubdirs
Source: "out\tools\*"; DestDir: "{app}\tools"; Flags: ignoreversion recursesubdirs
Source: "out\assets\*"; DestDir: "{app}\assets"; Flags: ignoreversion recursesubdirs

[Icons]
Name: "{group}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"
Name: "{autodesktop}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; Tasks: desktopicon

[Registry]
; 防火墙入站规则：8123/8124/8125（HTTP / WS / UDP 发现）。端口是冻结的（规格 R2），不要改。
Root: HKCU; Subkey: "Software\MonitorX"; ValueType: none; Flags: createvalueifdoesntexist

[Run]
Filename: "netsh.exe"; Parameters: "advfirewall firewall add rule name=""MonitorX HTTP"" dir=in action=allow protocol=TCP localport=8123"; Flags: runhidden
Filename: "netsh.exe"; Parameters: "advfirewall firewall add rule name=""MonitorX WS"" dir=in action=allow protocol=TCP localport=8124"; Flags: runhidden
Filename: "netsh.exe"; Parameters: "advfirewall firewall add rule name=""MonitorX Discovery"" dir=in action=allow protocol=UDP localport=8125"; Flags: runhidden
Filename: "{app}\{#MyAppExeName}"; Description: "启动 {#MyAppName}"; Flags: nowait postinstall skipifsilent

[UninstallRun]
Filename: "netsh.exe"; Parameters: "advfirewall firewall delete rule name=""MonitorX HTTP"""; Flags: runhidden; RunOnceId: "fw1"
Filename: "netsh.exe"; Parameters: "advfirewall firewall delete rule name=""MonitorX WS"""; Flags: runhidden; RunOnceId: "fw2"
Filename: "netsh.exe"; Parameters: "advfirewall firewall delete rule name=""MonitorX Discovery"""; Flags: runhidden; RunOnceId: "fw3"

[UninstallDelete]
; 配对 token / 游戏白名单 / 局时记录都留在 %APPDATA%\MonitorX，卸载不清（用户数据）

[Code]
procedure CurStepChanged(CurStep: TSetupStep);
begin
  if CurStep = ssPostInstall then
  begin
    if WizardIsTaskSelected('autostart') then
      RegWriteStringValue(HKEY_CURRENT_USER,
        'Software\Microsoft\Windows\CurrentVersion\Run', 'MonitorX',
        ExpandConstant('"{app}\{#MyAppExeName}" --no-tray'));
  end;
end;
