@echo off
chcp 65001 >nul
cd /d "%~dp0"
set "JAVA_HOME=C:\Program Files\Java\jdk-17"
set "MVN_CMD=C:\Users\thanh\.gemini\antigravity\scratch\tools\apache-maven-3.9.9\bin\mvn.cmd"
if not exist "%MVN_CMD%" set "MVN_CMD=C:\Program Files\JetBrains\IntelliJ IDEA 2026.1\plugins\maven\lib\maven3\bin\mvn.cmd"
if not exist "%MVN_CMD%" set "MVN_CMD=mvn"

echo [1/3] Dang dung server cu tren cong 8088 (neu co)...
powershell -NoProfile -Command "Get-NetTCPConnection -LocalPort 8088 -State Listen -ErrorAction SilentlyContinue | ForEach-Object { Stop-Process -Id $_.OwningProcess -Force -ErrorAction SilentlyContinue }"

echo [2/3] Dang build lai cinemac-java-web-2.0.0.jar...
call "%MVN_CMD%" package -DskipTests
if errorlevel 1 (
    echo Build that bai!
    pause
    exit /b 1
)

echo [3/3] Dang khoi dong CineMac Java 17 Web tai http://localhost:8088 ...
start "" "http://localhost:8088"
"%JAVA_HOME%\bin\java.exe" -jar "target\cinemac-java-web-2.0.0.jar"
pause
