@echo off
setlocal
cd /d "%~dp0"

set "JAR_PATH="
if exist "%~dp0pe-java-bridge-1.0.0.jar" (
    set "JAR_PATH=%~dp0pe-java-bridge-1.0.0.jar"
) else if exist "%~dp0target\pe-java-bridge-1.0.0.jar" (
    set "JAR_PATH=%~dp0target\pe-java-bridge-1.0.0.jar"
)

if "%JAR_PATH%"=="" (
    echo [ERROR] Could not find pe-java-bridge-1.0.0.jar next to run.bat or in target\.
    if exist "%~dp0pom.xml" (
        echo Run "mvn clean package" first or place pe-java-bridge-1.0.0.jar in this folder.
    )
    pause
    exit /b 1
)

set "WORKERS=%NUMBER_OF_PROCESSORS%"
if "%WORKERS%"=="" set "WORKERS=4"

echo Starting PE-Java Bridge Proxy...
echo   Java 1.8.8 Listen : 127.0.0.1:25565
echo   MCPE Backend      : 91.196.32.177:19132 (0.14.3 p70)
echo   Worker Cores      : %WORKERS%
echo.

java -Xms256m -Xmx1G -Dio.netty.noUnsafe=true -jar "%JAR_PATH%" --bind-host 0.0.0.0 --bind-port 25565 --target-host 91.196.32.177 --target-port 19132 --pe-version 0.14.3 --workers %WORKERS%

echo.
pause
