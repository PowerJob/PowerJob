@echo off
@if not "%ECHO%" == ""  echo %ECHO%
@if "%OS%" == "Windows_NT"  setlocal

set APP_BOOT=powerjob-server-starter
set APP_VERSION=5.1.2.2
Title %APP_BOOT% V%APP_VERSION% Install

set BASE_PATH=.\
if "%OS%" == "Windows_NT" set BASE_PATH=%~dp0%
cd /d %BASE_PATH%\..
set BASE_PATH=%cd%
set conf_dir=%BASE_PATH%\config

set ARCH=%PROCESSOR_ARCHITECTURE%
if "%ARCH%"=="AMD64" (
    set ARCH=x86_64
) else (
    if "%ARCH%"=="ARM64" (
       set ARCH=aarch64
    )else (
       set ARCH=x86
    ) 
)

setlocal enabledelayedexpansion
for %%f in (*.jar) do (
    set filename=%%~nf
    set version=!filename:*-=!
    set version=!version:*-=!
    echo !version! > version.txt
    echo "!version!"
)
endlocal

for /f %%a in (version.txt) do set APP_VERSION=%%a
del version.txt

cd /d %BASE_PATH%\bin

set DESC=Spring Boot Demo
set target=%BASE_PATH%\bin\start.bat
set shortcut=%APP_BOOT%
set icon=%systemroot%\system32\shell32.dll,-47

(echo Set WshShell=CreateObject("WScript.Shell"^)
echo strDesKtop=WshShell.SpecialFolders("DesKtop"^)
echo Set oShellLink=WshShell.CreateShortcut(strDesKtop^&"\%APP_BOOT%.lnk"^)
echo oShellLink.TargetPath="%target%"
echo oShellLink.IconLocation="%icon%"
echo oShellLink.WorkingDirectory="%BASE_PATH%"
echo oShellLink.WindowStyle=1
echo oShellLink.Description="%APP_BOOT%"
echo oShellLink.Save)>makelnk.vbs
makelnk.vbs
del /f /q makelnk.vbs
echo ==============================================================
copy /y nssm-%ARCH%.exe nssm.exe
nssm stop %APP_BOOT% 
nssm remove %APP_BOOT%  confirm
nssm install %APP_BOOT% "C:\Windows\System32\cmd.exe" "/c %target%"
::nssm install %APP_BOOT% "C:\Windows\System32\cmd.exe" --start-dir "%BASE_PATH%\bin" --arguments "start.bat"
::nssm set %APP_BOOT% AppDirectory "%BASE_PATH%\bin"
::nssm set %APP_BOOT% Arguments "start.bat"
nssm start %APP_BOOT%
echo ==============================================================
echo PATH: %BASE_PATH%
echo APP: %APP_BOOT%
echo VERSION: %APP_VERSION%
echo ARCH: %ARCH%
echo OS: %OS%
echo REG: OK
echo ==============================================================
timeout /T 5 /NOBREAK