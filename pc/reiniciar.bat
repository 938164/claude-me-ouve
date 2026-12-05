@echo off
cd /d "%~dp0"
powershell -NoProfile -Command "Get-CimInstance Win32_Process | Where-Object { $_.CommandLine -like '*jarvis_pc.py*' -and $_.Name -notlike 'powershell*' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }"
timeout /t 2 /nobreak >nul
set PYTHONIOENCODING=utf-8
start "" /min cmd /c "venv\Scripts\pythonw.exe jarvis_pc.py > run.txt 2>&1"
