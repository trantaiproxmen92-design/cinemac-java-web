@echo off
chcp 65001 >nul
cd /d "%~dp0"
echo ====================================================================
echo   CINEMAC AI STUDIO - JAVA 17 WEB SERVER
echo   Mo trinh duyet tai: http://localhost:8088
echo ====================================================================
echo.
start "" "http://localhost:8088"
"C:\Program Files\Java\jdk-17\bin\java.exe" -jar "target\cinemac-java-web-2.0.0.jar"
pause
