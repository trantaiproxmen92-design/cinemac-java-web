@echo off
chcp 65001 >nul
cd /d "%~dp0"
echo ====================================================================
echo   CINEMAC AI STUDIO - JAVA 17 WEB SERVER
echo   Mo trinh duyet tai: http://localhost:8088
echo ====================================================================
echo.
if not exist "target\cinemac-java-web-2.0.0.jar" (
    echo Khong tim thay target\cinemac-java-web-2.0.0.jar! Hay chay Rebuild_Va_Chay.bat truoc.
    pause
    exit /b 1
)
echo Dang kiem tra va dung server cu tren cong 8088 (neu co)...
powershell -NoProfile -Command "Get-NetTCPConnection -LocalPort 8088 -State Listen -ErrorAction SilentlyContinue | ForEach-Object { Stop-Process -Id $_.OwningProcess -Force -ErrorAction SilentlyContinue }"
start "" "http://localhost:8088"
"C:\Program Files\Java\jdk-17\bin\java.exe" -Djava.net.preferIPv4Stack=true -jar "target\cinemac-java-web-2.0.0.jar"
pause
