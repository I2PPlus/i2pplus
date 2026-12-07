@echo off

::
:: This should have been changed by the installer
::
set _I2PHOME=%INSTALL_PATH%

:: In case the autodetection fails or a specific Java binary is needed,
:: uncomment the next line and set the full path to "java.exe"
::
REM set JAVA=

::
:: If we find Java in the path, or a specific Java binary was set, let's use
:: it instead of figuring it out ourselves.
::
if defined JAVA (
    goto ping
) else (
    for %%I in (java.exe) do set JAVA=%%~$PATH:I
)
::
:: Does "elif" exist in Windows? It doesn't seem to...
::
if defined JAVA GOTO ping

::
:: We should only end up here if Java isn't in the path
::
setlocal ENABLEEXTENSIONS
set KEY1="HKLM\SOFTWARE\JavaSoft\Java Runtime Environment"
set KEY2="HKLM\SOFTWARE\Wow6432Node\JavaSoft\Java Runtime Environment"
set VALUE_NAME=CurrentVersion

::
:: The key specified in the KEY1 variable should exist on 32bit windows
:: and 64bit Windows with a 64bit JRE.
::
:: The key specified in KEY2 will be used on 64bit windows with a 32-bit JRE.
::
reg query %KEY1% 2>nul && set KEY_NAME=%KEY1% || set KEY_NAME=%KEY2%

::
:: Get the current version from the registry
::
FOR /F "tokens=2,*" %%A IN ('REG QUERY %KEY_NAME% /v %VALUE_NAME% 2^>nul') DO (
    set VersionValue=%%B
)

::
:: Since we didn't find the registry keys (and JAVA wasn't set in this script),
:: we'll quit.
::
if not defined VersionValue (
    @echo Unable to find %KEY_NAME%\%VALUE_NAME% in the registry.
    @echo Please edit this script and manually set the variable JAVA.
    goto end
)

set JAVA_CURRENT=%KEY_NAME%\%VersionValue%
set J_HOME=JavaHome

::
:: Get the Java Home
::
FOR /F "tokens=2,*" %%A IN ('REG QUERY %JAVA_CURRENT% /v %J_HOME% 2^>nul') DO (
    set JAVA_PATH=%%B
)

if not defined JAVA (set JAVA="%JAVA_PATH%\bin\java.exe")

:ping
::
:: The binary in "%JAVA%" should exist, assuming it was set by us. Perhaps it
:: won't if the user specified it manually. Let's check to be sure.
::
if not exist "%JAVA%" (
    echo. Could not find "%JAVA%". Please ensure that the variable JAVA
    echo. refers to a path that exists.
    goto end
)

::
:: --enable-native-access is a Java 21 option, and an older runtime rejects an
:: unrecognised switch outright, so ask the installed runtime whether it takes
:: the flag rather than assuming it is new enough.
::
set NATIVE=
"%JAVA%" --enable-native-access=ALL-UNNAMED -version >nul 2>&1 && set NATIVE=--enable-native-access=ALL-UNNAMED

::
:: Everything on the command line is an argument to the ping command:
:: i2ping -n 5 -t 20000 host.i2p runs "ping -n 5 -t 20000 host.i2p". The run
:: builds a fresh destination and client tunnels, so the destination being
:: pinged sees that destination and not this router.
::
if "%*"=="" (
    echo  Usage: i2ping [options] ^<b32^|b64^|host^>
    echo.
    echo    -c            require 5 consecutive pongs to report success
    echo    -n ^<count^>    pings to send, default 10
    echo    -t ^<ms^>       time to wait for one pong, default 90000 ms
    echo    -f ^<port^>     source port, default 0
    echo    -p ^<port^>     destination port, default 0
    echo.
    echo  Exit status: 0 if any pong arrived, 1 if none did, 2 if nothing resolved.
    goto end
)

"%JAVA%" %NATIVE% -jar "%_I2PHOME%\lib\i2ptunnel.jar" -die -e "ownDest yes" -e "ping %*"

:end
