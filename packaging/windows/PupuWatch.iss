#ifndef AppVersion
  #define AppVersion "0.1.0"
#endif
#ifndef AppImageDir
  #error AppImageDir must point to the jpackage app-image directory
#endif
#ifndef OutputDir
  #define OutputDir "."
#endif

[Setup]
AppId={{A08A76B4-EE15-49BE-9B65-4D42A79B3555}
AppName=Pupu Watch
AppVersion={#AppVersion}
AppPublisher=Pupu Watch
DefaultDirName={localappdata}\Programs\PupuWatch
DefaultGroupName=Pupu Watch
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
OutputDir={#OutputDir}
OutputBaseFilename=PupuWatch-{#AppVersion}-Setup
Compression=lzma2
SolidCompression=yes
WizardStyle=modern
UninstallDisplayIcon={app}\PupuWatch.exe

[Files]
Source: "{#AppImageDir}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{autoprograms}\Pupu Watch"; Filename: "{app}\PupuWatch.exe"
Name: "{autodesktop}\Pupu Watch"; Filename: "{app}\PupuWatch.exe"; Tasks: desktopicon

[Tasks]
Name: "desktopicon"; Description: "Создать ярлык на рабочем столе"; GroupDescription: "Дополнительные значки:"; Flags: unchecked

[Registry]
; Per-user URI protocol registration, no administrator rights required.
Root: HKCU; Subkey: "Software\Classes\pupuwatch"; ValueType: string; ValueName: ""; ValueData: "URL:Pupu Watch Room"; Flags: uninsdeletekey
Root: HKCU; Subkey: "Software\Classes\pupuwatch"; ValueType: string; ValueName: "URL Protocol"; ValueData: ""
Root: HKCU; Subkey: "Software\Classes\pupuwatch\DefaultIcon"; ValueType: string; ValueName: ""; ValueData: "{app}\PupuWatch.exe,0"
Root: HKCU; Subkey: "Software\Classes\pupuwatch\shell\open\command"; ValueType: string; ValueName: ""; ValueData: """{app}\PupuWatch.exe"" ""%1"""

[Run]
Filename: "{app}\PupuWatch.exe"; Description: "Запустить Pupu Watch"; Flags: nowait postinstall skipifsilent
