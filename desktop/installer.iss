#ifndef BundleDir
  #define BundleDir "dist\PlannerPro"
#endif

[Setup]
AppId=PlannerPro.Desktop
AppName=Planner Pro
AppVersion=0.1.0
DefaultDirName={localappdata}\Programs\PlannerPro
DefaultGroupName=Planner Pro
OutputDir=dist
OutputBaseFilename=PlannerPro-Setup
PrivilegesRequired=lowest
Compression=lzma2
SolidCompression=yes
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
WizardStyle=modern
UninstallDisplayIcon={app}\PlannerPro.exe

[Languages]
Name: "brazilianportuguese"; MessagesFile: "compiler:Languages\BrazilianPortuguese.isl"

[Files]
Source: "{#BundleDir}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\Planner Pro"; Filename: "{app}\PlannerPro.exe"
