Unicode True
!include "MUI2.nsh"
!include "x64.nsh"
!include "FileFunc.nsh"

!define APP_NAME "FAST Video Downloader"
!define APP_VERSION "2.0.4"
!define SHELL_ICON "${APP_NAME}.ico"
!define START_SHORTCUT "$SMPROGRAMS\FAST Technologies\${APP_NAME}.lnk"
!define UNINSTALL_KEY "Software\Microsoft\Windows\CurrentVersion\Uninstall\FASTVideoDownloader"

!ifndef PAYLOAD
!define PAYLOAD "..\dist\FAST Video Downloader-win32-x64"
!endif
!ifndef OUTPUT
!define OUTPUT "..\dist\${APP_NAME} ${APP_VERSION}.exe"
!endif

Name "${APP_NAME} ${APP_VERSION}"
OutFile "${OUTPUT}"
InstallDir "$PROGRAMFILES64\FAST Technologies\${APP_NAME}"
RequestExecutionLevel admin
SetCompressor zlib
VIProductVersion "${APP_VERSION}.0"
VIAddVersionKey "ProductName" "${APP_NAME}"
VIAddVersionKey "FileDescription" "FAST Video Downloader Setup"
VIAddVersionKey "FileVersion" "${APP_VERSION}"
VIAddVersionKey "CompanyName" "FAST Technologies"
VIAddVersionKey "LegalCopyright" "FAST Technologies ©"
!define MUI_ICON "fast.ico"
!define MUI_UNICON "fast.ico"

!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_COMPONENTS
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "English"

Function .onInit
  ${IfNot} ${RunningX64}
    MessageBox MB_OK|MB_ICONSTOP "This installer requires 64-bit Windows."
    Abort
  ${EndIf}
  SetRegView 64
  SetShellVarContext all
  ${GetParameters} $0
  ${GetOptions} $0 "/FASTUPDATE=" $1
  ${IfNot} ${Errors}
    System::Call 'kernel32::OpenProcess(i 0x00100000, i 0, i r1) p .r2'
    ${If} $2 != 0
      System::Call 'kernel32::WaitForSingleObject(p r2, i 35000) i .r3'
      System::Call 'kernel32::CloseHandle(p r2)'
      ${If} $3 != 0
        SetErrorLevel 2
        Quit
      ${EndIf}
    ${EndIf}
  ${EndIf}
FunctionEnd

Function un.onInit
  SetRegView 64
  SetShellVarContext all
FunctionEnd

Function .onInstSuccess
  ; Ask Explorer and Search to refresh these updated shell items.
  System::Call 'shell32::SHChangeNotify(i 0x2000, i 0x0005, w "${START_SHORTCUT}", p 0)'
  System::Call 'shell32::SHChangeNotify(i 0x2000, i 0x0005, w "$INSTDIR\${APP_NAME}.exe", p 0)'
FunctionEnd

Function .onVerifyInstDir
  IfFileExists "$INSTDIR\FAST Video Downloader.exe" 0 scan
  IfFileExists "$INSTDIR\resources\app\windows\fast.ico" accepted
  scan:
    ClearErrors
    FindFirst $0 $1 "$INSTDIR\*"
    IfErrors accepted
  check:
    StrCmp $1 "." next
    StrCmp $1 ".." next
    FindClose $0
    Abort
  next:
    ClearErrors
    FindNext $0 $1
    IfErrors finished
    Goto check
  finished:
    FindClose $0
  accepted:
FunctionEnd

Section "FAST Video Downloader" App
  SectionIn RO
  SetOutPath "$INSTDIR"
  File /r "${PAYLOAD}\*"
  SetOutPath "$INSTDIR\resources"
  File "/oname=${SHELL_ICON}" "fast.ico"
  SetOutPath "$INSTDIR"
  WriteUninstaller "$INSTDIR\Uninstall.exe"
  CreateDirectory "$SMPROGRAMS\FAST Technologies"
  CreateShortcut "${START_SHORTCUT}" "$INSTDIR\FAST Video Downloader.exe" "" "$INSTDIR\resources\${SHELL_ICON}"
  WriteRegStr HKLM "${UNINSTALL_KEY}" "DisplayName" "${APP_NAME}"
  WriteRegStr HKLM "${UNINSTALL_KEY}" "DisplayVersion" "${APP_VERSION}"
  WriteRegStr HKLM "${UNINSTALL_KEY}" "Publisher" "FAST Technologies"
  WriteRegStr HKLM "${UNINSTALL_KEY}" "InstallLocation" "$INSTDIR"
  WriteRegStr HKLM "${UNINSTALL_KEY}" "DisplayIcon" "$INSTDIR\resources\${SHELL_ICON}"
  WriteRegStr HKLM "${UNINSTALL_KEY}" "UninstallString" '$\"$INSTDIR\Uninstall.exe$\"'
  WriteRegDWORD HKLM "${UNINSTALL_KEY}" "NoModify" 1
  WriteRegDWORD HKLM "${UNINSTALL_KEY}" "NoRepair" 1
  ${GetSize} "$INSTDIR" "/S=0K" $0 $1 $2
  WriteRegDWORD HKLM "${UNINSTALL_KEY}" "EstimatedSize" $0
SectionEnd

Section /o "Desktop shortcut"
  CreateShortcut "$DESKTOP\FAST Video Downloader.lnk" "$INSTDIR\FAST Video Downloader.exe" "" "$INSTDIR\resources\${SHELL_ICON}"
SectionEnd

Section "Uninstall"
  Delete "${START_SHORTCUT}"
  RMDir "$SMPROGRAMS\FAST Technologies"
  Delete "$DESKTOP\FAST Video Downloader.lnk"
  DeleteRegKey HKLM "${UNINSTALL_KEY}"
  RMDir /r "$INSTDIR\locales"
  RMDir /r "$INSTDIR\resources"
  Delete "$INSTDIR\FAST Video Downloader.exe"
  Delete "$INSTDIR\LICENSE"
  Delete "$INSTDIR\LICENSES.chromium.html"
  Delete "$INSTDIR\chrome_100_percent.pak"
  Delete "$INSTDIR\chrome_200_percent.pak"
  Delete "$INSTDIR\d3dcompiler_47.dll"
  Delete "$INSTDIR\dxcompiler.dll"
  Delete "$INSTDIR\dxil.dll"
  Delete "$INSTDIR\ffmpeg.dll"
  Delete "$INSTDIR\icudtl.dat"
  Delete "$INSTDIR\libEGL.dll"
  Delete "$INSTDIR\libGLESv2.dll"
  Delete "$INSTDIR\resources.pak"
  Delete "$INSTDIR\snapshot_blob.bin"
  Delete "$INSTDIR\v8_context_snapshot.bin"
  Delete "$INSTDIR\version"
  Delete "$INSTDIR\vk_swiftshader.dll"
  Delete "$INSTDIR\vk_swiftshader_icd.json"
  Delete "$INSTDIR\vulkan-1.dll"
  Delete "$INSTDIR\Uninstall.exe"
  RMDir "$INSTDIR"
SectionEnd
