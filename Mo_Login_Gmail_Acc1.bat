@echo off
chcp 65001 >nul
cd /d "%~dp0"
set "PROFILE=%~dp0du_lieu\chrome_ai\acc_1"
set "EDGE=C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe"
if not exist "%EDGE%" set "EDGE=C:\Program Files\Microsoft\Edge\Application\msedge.exe"
if not exist "%PROFILE%" mkdir "%PROFILE%"

echo Dang dong nhe nhang cua so Edge cu cua Tai khoan #1 (neu co) de luu cookie...
powershell -NoProfile -Command "$t='%PROFILE%'.ToLower(); $procs=Get-CimInstance Win32_Process -Filter \"Name = 'msedge.exe'\" | Where-Object { $_.CommandLine -and $_.CommandLine.ToLower().Contains($t) }; foreach($cp in $procs){ $gp=Get-Process -Id $cp.ProcessId -ErrorAction SilentlyContinue; if($gp -and $gp.MainWindowHandle -ne 0){ $gp.CloseMainWindow() | Out-Null } }; $dl=(Get-Date).AddSeconds(6); while((Get-Date)-lt $dl){ if(-not (Get-CimInstance Win32_Process -Filter \"Name = 'msedge.exe'\" | Where-Object { $_.CommandLine -and $_.CommandLine.ToLower().Contains($t) })){ break }; Start-Sleep -Milliseconds 250 }; Get-CimInstance Win32_Process -Filter \"Name = 'msedge.exe'\" | Where-Object { $_.CommandLine -and $_.CommandLine.ToLower().Contains($t) } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }"

echo Dang mo cua so Edge de dang nhap Gmail Tai khoan #1...
start "" "%EDGE%" --user-data-dir="%PROFILE%" --profile-directory=Default --disable-background-mode --no-first-run --no-default-browser-check --new-window --disable-features=EnableBoundSessionCredentials,DeviceBoundSessions --window-position=90,55 --window-size=1220,820 "https://accounts.google.com/ServiceLogin?continue=https%%3A%%2F%%2Faistudio.google.com%%2Fprompts%%2Fnew_chat"
