@echo off
@if not "%ECHO%" == ""  echo %ECHO%
@if "%OS%" == "Windows_NT"  setlocal

set APP_BOOT=powerjob-server-starter
Title %APP_BOOT%

set BASE_PATH=.\
if "%OS%" == "Windows_NT" set BASE_PATH=%~dp0%
cd /d %BASE_PATH%\..
set BASE_PATH=%cd%
set BASE_BIN=%BASE_PATH%\bin

set conf_dir=%BASE_BIN%\config
set daemon=false
IF ["%*"] EQU ["-Ddaemon=true"] (
	set daemon=true
)

set ARCH=%PROCESSOR_ARCHITECTURE%
if "%ARCH%"=="AMD64" (
    set ARCH=x86_64
) else (
    if "%ARCH%"=="ARM64" (
       set ARCH=aarch64
    ) 
)

cd /d %BASE_BIN%

setlocal enabledelayedexpansion
for %%f in (*.jar) do (
    set filename=%%~nf
    call :get_version "!filename!" version
    echo !version! > version.txt
)
endlocal

for /f %%v in (version.txt) do set APP_VERSION=%%v
del version.txt

cd /d %BASE_PATH%

set CONF=%conf_dir%\application.properties
set LOG_CONF=%conf_dir%\log4j2.properties
set ENV_ACTIVE=%~1
set ACTIVE_KEY=spring.profiles.active
IF ["%ENV_ACTIVE%"] EQU [""] (
	setlocal enabledelayedexpansion
	call :get_value "%CONF%" "%ACTIVE_KEY%" ENV_ACTIVE
	echo !ENV_ACTIVE!>ENV_ACTIVE.txt
	endlocal
	set /p ENV_ACTIVE=<ENV_ACTIVE.txt
	del ENV_ACTIVE.txt
) else (
	setlocal enabledelayedexpansion
	call :set_value "%CONF%" "%ACTIVE_KEY%" "%ENV_ACTIVE%"
	endlocal
)
echo ==ENV_ACTIVE:%ENV_ACTIVE%===

setlocal enabledelayedexpansion
call :get_value "%CONF%" "server.port" HTTP_PORT
call :localIP SERVER_IP
echo SERVER_IP:%SERVER_IP%,HTTP_PORT:%HTTP_PORT%
endlocal

set APP_NAME=%APP_BOOT%-%ENV_ACTIVE%
IF ["%JAVA_HEAP_OPTS%"] EQU [""] (
    set JAVA_HEAP_OPTS= -Xms512M -Xmx512M -Xss1m -XX:MaxRAMPercentage=80.0 -XX:+UseG1GC
)
set JAVA_ENV=%*
::set JAVA_HEAP_OPTS= -Xms128M -Xmx256M -Xss1m -XX:MaxRAMPercentage=80.0 -XX:+UseConcMarkSweepGC
set BASE_LIB=%BASE_PATH%\lib\
IF exist "%BASE_LIB%" (
    set JAVA_HEAP_OPTS=%JAVA_HEAP_OPTS% -Dloader.path=%BASE_LIB%
)

IF not exist "%BASE_PATH%\logs" (
    mkdir "%BASE_PATH%\logs"
) else (
	del /s /q "%BASE_PATH%\logs\*" >nul 2>&1
)
IF not exist "%BASE_PATH%\logs\system_%ENV_ACTIVE%.log" (
    echo.> "%BASE_PATH%\logs\system_%ENV_ACTIVE%.log"
)
IF exist "%LOG_CONF%" (
    setlocal enabledelayedexpansion
    call :set_value "%LOG_CONF%" "appender.rolling.fileName" "%BASE_PATH%\logs\system_%ENV_ACTIVE%.log"
    call :set_value "%LOG_CONF%" "appender.rolling.filePattern" "%BASE_PATH%\logs\system_%ENV_ACTIVE%_%%%%d{yyyy-MM-dd}-%%%%i.log.gz"
    endlocal
)
set CLASSPATH=%CLASSPATH%;%conf_dir%;%CONF%;%LOG_CONF%;%BASE_PATH%;
echo ===JAVA_HEAP_OPTS:%JAVA_HEAP_OPTS%

set JAVA_OPTS= -server %JAVA_ENV% %JAVA_HEAP_OPTS% -DAPP_NAME=%APP_BOOT% -Dbase.path=%BASE_PATH% -XX:+UseCompressedOops -XX:+UnlockExperimentalVMOptions -XX:+UseCGroupMemoryLimitForHeap

echo ==============================================================
echo PATH: %BASE_PATH%
echo APP: %APP_BOOT%
echo VERSION: %APP_VERSION%
echo ARCH: %ARCH%
setlocal enabledelayedexpansion
call :sys_info "ProductName" OS_VERSION
call :sys_info "ReleaseId" OS_ID
echo OS: %OS_VERSION% (%OS% %OS_ID%)
endlocal
echo JAVA_OPTS: %JAVA_OPTS%
echo CLASSPATH: %CLASSPATH%
echo ==============================================================
echo %APP_BOOT% Starting[daemon=%daemon%] ...

if "%daemon%" == "true" (
	start javaw %JAVA_OPTS% -classpath "%CLASSPATH%" -jar %BASE_BIN%\%APP_BOOT%-%APP_VERSION%.jar --logging.config=%LOG_CONF%
) else (
	java %JAVA_OPTS% -classpath "%CLASSPATH%" -jar %BASE_BIN%\%APP_BOOT%-%APP_VERSION%.jar --logging.config=%LOG_CONF%
) 

echo %APP_BOOT% START OK


:get_version
setlocal
set "full_str=%~1"
set "split_str=%full_str:-= %"
set "total=0"
set "found=0"

::split '-' to array
for %%a in (%split_str%) do (
    set /a total+=1
    set "seg[!total!]=%%a"
)

::desc find first ^[0-9]
for /l %%i in (%total%, -1, 1) do (
    if !found! equ 0 (
        echo !seg[%%i]! | findstr "^[0-9]" >nul
        if !errorlevel! equ 0 (
            set /a found=%%i
        )
    )
)

::join seg --> end
set "output="
if !found! gtr 0 (
    for /l %%j in (!found!, 1, %total%) do (
        set "output=!output!-!seg[%%j]!"
    )
    set "output=!output:~1!"
)

endlocal & set "%2=%output%"
exit /b

:sys_info
setlocal
set "keyword=%~1"
for /f "tokens=2,*" %%a in ('reg query "HKLM\SOFTWARE\Microsoft\Windows NT\CurrentVersion" /v ProductName ^| findstr /i "ProductName"') do (
    set "win_edition=%%b"
)
for /f "tokens=3" %%a in ('reg query "HKLM\SOFTWARE\Microsoft\Windows NT\CurrentVersion" /v DisplayVersion ^| findstr /i "DisplayVersion"') do (
    set "release_id=%%a"
)
for /f "tokens=3" %%a in ('reg query "HKLM\SOFTWARE\Microsoft\Windows NT\CurrentVersion" /v CurrentBuild ^| findstr /i "CurrentBuild"') do (
    set "build_number=%%a"
)
for /f "tokens=3" %%a in ('reg query "HKLM\SOFTWARE\Microsoft\Windows NT\CurrentVersion" /v UBR ^| findstr /i "UBR"') do (
    set "ubr=%%a"
)
if defined ubr (
    set "full_version=!build_number!.!ubr!"
) else (
    set "full_version=!build_number!"
)
if "!keyword!"=="ProductName" (
   set "result=!win_edition!"
) 
if "!keyword!"=="ReleaseId" (
   set "result=!release_id!"
) 
if "!keyword!"=="CurrentBuild" (
   set "result=!build_number!"
) 
if "!keyword!"=="FullVersion" (
   set "result=!full_version!"
) 
endlocal & set "%2=%result%"
exit /b

:localIP
setlocal
for /f "tokens=2 delims=:" %%a in (
    'ipconfig ^| findstr /i "IPv4 Address"'
) do (
    set "ip=%%a"
    set "ip=!ip: =!"
    echo "ip:!ip!"
    
    if "!ip!"=="127.0.0.1" (
        goto :continue
    ) else (
        if not defined result (
            set "result=!ip!"
        )
    )
)
:continue
endlocal & set "%1=%result%"
exit /b

:get_value
setlocal
set "file=%~1"
set "key=%~2"
set "key_escaped=%key:.=\.%"
::echo =+++===%key%===%key_escaped%====%file%
if not exist "%file%" (
    echo  "%file% is not exist !" 
    exit /b 1
)

(
    for /f "usebackq delims=" %%a in ("%file%") do (
        set "line=%%a"
        set "line_escaped=!line:|=^|!"
        echo !line_escaped! | findstr /i "^[^#]*%key_escaped%\s*[=]" >nul
        if !errorlevel! equ 0 (
           echo !line!
        )
    )
) > temp_line.txt

set /p line=<temp_line.txt
del temp_line.txt
if defined line (
        for /f "tokens=1* delims==" %%a in ("!line!") do set "result=%%b"
)
set "result=%result: =%"
endlocal & set "%3=%result%"
exit /b

:set_value
setlocal
set "file=%~1"
set "key=%~2"
set "value=%~3"
set "key_escaped=%key:.=\.%"
set "value_escaped=%value:\=\\%"
set "temp_file=tmp.%RANDOM%"

if not exist "%file%" (
    echo  "%file% is not exist !" 
    exit /b 1
)

(
    for /f "usebackq delims=" %%a in ("%file%") do (
        set "line=%%a"
        set "line_escaped=!line:|=^|!"
        set "line_escaped=!line_escaped:%=^%!"
        echo !line_escaped! | findstr /i "^[^#]*%key_escaped%\s*[=]" >nul
        if !errorlevel! equ 0 (
           echo %key%=%value_escaped%
        ) else (
            echo !line!
        )
    )
) > %temp_file%

move /y %temp_file% %file% >nul

endlocal
exit /b