; ============================================================================
; 轻舟 Qingzhou - Inno Setup 6 安装脚本
; 安装/卸载、快捷方式、卸载入口均由 Inno Setup 负责；此处仅声明业务配置。
; 编译：ISCC.exe /DPayloadDir=<publish 目录> Qingzhou.iss
; ============================================================================
#ifndef PayloadDir
#define PayloadDir "..\..\..\dist\qz-publish-tmp"
#endif
#ifndef OutputDirPath
#define OutputDirPath "..\..\..\dist"
#endif

#define AppName "轻舟"
#define AppNameEn "Qingzhou"
#define AppVersion "0.1.6"
#define AppPublisher "南黎之风"
#define AppURL "https://notos.space"
#define AppExe "Qingzhou.exe"
#define MenuKey "QingzhouSend"
#define MenuLabel "使用“轻舟”发送"

[Setup]
AppId={{6F2A4D18-9C35-4B7E-A1D0-83E5B7C24F91}
AppName={#AppName}
AppVersion={#AppVersion}
AppVerName={#AppName} V{#AppVersion}
AppPublisher={#AppPublisher}
AppPublisherURL={#AppURL}
AppSupportURL={#AppURL}
AppUpdatesURL={#AppURL}
VersionInfoVersion=0.1.6.0
VersionInfoCompany={#AppPublisher}
VersionInfoDescription={#AppName} 局域网文件传输
DefaultDirName={autopf}\{#AppNameEn}
DefaultGroupName={#AppName}
UninstallDisplayIcon={app}\{#AppExe}
UninstallDisplayName={#AppName} V{#AppVersion}
SetupIconFile=..\Qingzhou.Windows\Assets\qingzhou.ico
OutputDir={#OutputDirPath}
OutputBaseFilename=Qingzhou-v0.1.6-setup
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
DisableProgramGroupPage=yes
MinVersion=10.0
; 应用由脚本在不修改系统的前提下按产品名结束；卸载后不重新拉起应用。
RestartApplications=no

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Messages]
english.SetupWindowTitle=轻舟 安装向导
english.WelcomeLabel1=欢迎使用 轻舟 安装向导
english.WelcomeLabel2=本向导将在你的电脑上安装 轻舟 V0.1.6，用于局域网内快速发现设备与传输文件。
english.ClickNext=点击“下一步”继续，或点击“取消”退出安装向导。
english.ButtonNext=下一步(&N) >
english.ButtonBack=< 上一步(&B)
english.ButtonCancel=取消
english.ButtonInstall=安装(&I)
english.ButtonFinish=完成(&F)
english.SelectDirLabel3=安装向导将把 轻舟 安装到以下文件夹中。
english.SelectDirBrowseLabel=若要安装到其他文件夹，点击“浏览”并选择其他位置。点击“下一步”继续。
english.BrowseDialogTitle=浏览文件夹
english.ReadyLabel1=安装向导已就绪，可以开始安装 轻舟 了。
english.ReadyLabel2a=点击“安装”继续安装，或点击“上一步”修改设置。
english.FinishedHeadingLabel=轻舟 安装完成
english.FinishedLabel=安装向导已在你的电脑上完成 轻舟 的安装。
english.FinishedLabelNoIcons=安装向导已在你的电脑上完成 轻舟 的安装。
english.ConfirmUninstall=是否确实要完全删除 轻舟 及其所有组件？

[Tasks]
Name: "desktopicon"; Description: "创建桌面快捷方式"; GroupDescription: "附加任务:"; Flags: unchecked
Name: "contextmenu"; Description: "在文件与文件夹右键菜单中添加「使用“轻舟”发送」（位于「显示更多选项」中）"; GroupDescription: "附加任务:"; Flags: unchecked

[Files]
Source: "{#PayloadDir}\{#AppExe}"; DestDir: "{app}"; DestName: "{#AppExe}"; Flags: ignoreversion

[Icons]
Name: "{group}\{#AppName}"; Filename: "{app}\{#AppExe}"
Name: "{group}\卸载 {#AppName}"; Filename: "{uninstallexe}"
Name: "{autodesktop}\{#AppName}"; Filename: "{app}\{#AppExe}"; Tasks: desktopicon

[Run]
Filename: "{app}\{#AppExe}"; Description: "立即启动轻舟"; Flags: nowait postinstall skipifsilent

[UninstallDelete]
; 清理应用运行时创建的外观设置目录；已下载的用户文件不会删除，仅在目录为空时移除接收目录。
Type: filesandordirs; Name: "{userappdata}\Qingzhou"
Type: dirifempty; Name: "{app}"
Type: dirifempty; Name: "{group}"

[Code]
const
  FileVerb = 'Software\Classes\*\shell\{#MenuKey}';
  FolderVerb = 'Software\Classes\Directory\shell\{#MenuKey}';
  LegacyVerb = 'Software\Classes\Directory\Background\shell\{#MenuKey}';

function MenuCommand(const Argument: String): String;
begin
  Result := '"' + ExpandConstant('{app}\{#AppExe}') + '" --send "' + Argument + '"';
end;

function IsOurCommand(const Key, Argument: String): Boolean;
var
  Actual: String;
begin
  { Match by our executable name + --send argument so an install moved to another directory can
    still be updated or cleaned up, while another product's verb is never touched. }
  Result := RegQueryStringValue(HKEY_CURRENT_USER, Key + '\command', '', Actual) and
    (Pos(LowerCase('{#AppExe}" --send "' + Argument + '"'), LowerCase(Actual)) > 0);
end;

function MatchesValue(const Key, Name, Expected: String): Boolean;
var
  Actual: String;
begin
  Result := RegQueryStringValue(HKEY_CURRENT_USER, Key, Name, Actual) and (Actual = Expected);
end;

procedure RemoveValue(const Key, Name, Expected: String);
begin
  if MatchesValue(Key, Name, Expected) then
    RegDeleteValue(HKEY_CURRENT_USER, Key, Name);
end;

procedure RemoveValueContaining(const Key, Name, Needle: String);
var
  Actual: String;
begin
  if RegQueryStringValue(HKEY_CURRENT_USER, Key, Name, Actual) and
     (Pos(LowerCase(Needle), LowerCase(Actual)) > 0) then
    RegDeleteValue(HKEY_CURRENT_USER, Key, Name);
end;

procedure RemoveVerb(const Key, Argument: String);
begin
  if not IsOurCommand(Key, Argument) then Exit;
  RemoveValue(Key, '', '{#MenuLabel}');
  RemoveValueContaining(Key, 'Icon', '{#AppExe}');
  RemoveValue(Key, 'Position', 'Top');
  RegDeleteValue(HKEY_CURRENT_USER, Key + '\command', '');
  RegDeleteKeyIfEmpty(HKEY_CURRENT_USER, Key + '\command');
  RegDeleteKeyIfEmpty(HKEY_CURRENT_USER, Key);
end;

function CanRegister(const Key: String): Boolean;
begin
  Result := not RegKeyExists(HKEY_CURRENT_USER, Key) or IsOurCommand(Key, '%1');
end;

function RegisterVerb(const Key: String): Boolean;
begin
  Result := RegWriteStringValue(HKEY_CURRENT_USER, Key, '', '{#MenuLabel}') and
    RegWriteStringValue(HKEY_CURRENT_USER, Key, 'Icon', ExpandConstant('{app}\{#AppExe}')) and
    RegWriteStringValue(HKEY_CURRENT_USER, Key + '\command', '', MenuCommand('%1'));
  if not Result then
  begin
    RemoveValue(Key, '', '{#MenuLabel}');
    RemoveValueContaining(Key, 'Icon', '{#AppExe}');
    RegDeleteValue(HKEY_CURRENT_USER, Key + '\command', '');
    RegDeleteKeyIfEmpty(HKEY_CURRENT_USER, Key + '\command');
    RegDeleteKeyIfEmpty(HKEY_CURRENT_USER, Key);
  end;
end;

function TerminateRunningApp(): Boolean;
var
  ResultCode: Integer;
begin
  { Only this product's own executable is targeted; no other process, service or system
    component is touched. taskkill exit code 128 means there was no running instance. }
  Exec(ExpandConstant('{sys}\taskkill.exe'), '/F /IM "{#AppExe}"', '', SW_HIDE,
    ewWaitUntilTerminated, ResultCode);
  Sleep(250);
  Result := True;
end;

function InitializeSetup(): Boolean;
begin
  Result := TerminateRunningApp();
end;

function InitializeUninstall(): Boolean;
begin
  Result := TerminateRunningApp();
end;

procedure CurStepChanged(CurStep: TSetupStep);
var
  NewFileVerb: Boolean;
begin
  if CurStep <> ssPostInstall then Exit;
  RemoveVerb(LegacyVerb, '%V');
  if not WizardIsTaskSelected('contextmenu') then
  begin
    RemoveVerb(FileVerb, '%1');
    RemoveVerb(FolderVerb, '%1');
    Exit;
  end;
  NewFileVerb := not RegKeyExists(HKEY_CURRENT_USER, FileVerb);
  if CanRegister(FileVerb) and CanRegister(FolderVerb) and
     RegisterVerb(FileVerb) and RegisterVerb(FolderVerb) then Exit;
  if NewFileVerb then RemoveVerb(FileVerb, '%1');
  SuppressibleMsgBox('右键菜单注册失败或已有其他注册项。请检查当前用户的菜单配置。', mbError, MB_OK, IDOK);
end;

procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
var
  ProfileDir: String;
begin
  if CurUninstallStep <> usUninstall then Exit;
  RemoveVerb(FileVerb, '%1');
  RemoveVerb(FolderVerb, '%1');
  RemoveVerb(LegacyVerb, '%V');
  { Remove only empty legacy product keys from older builds; unrelated keys are untouched. }
  RegDeleteKeyIfEmpty(HKEY_CURRENT_USER, 'Software\Qingzhou\Installer');
  RegDeleteKeyIfEmpty(HKEY_CURRENT_USER, 'Software\Qingzhou');
  { Remove the receive folder only when it is empty; downloaded user files always stay. }
  ProfileDir := GetEnv('USERPROFILE');
  if ProfileDir = '' then ProfileDir := GetEnv('HOMEDRIVE') + GetEnv('HOMEPATH');
  if ProfileDir <> '' then RemoveDir(ProfileDir + '\Downloads\轻舟');
end;
