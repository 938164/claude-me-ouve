@echo off
cd /d "%~dp0"
echo %date% %time% > diag.txt
powershell -NoProfile -Command "Get-CimInstance Win32_Process | Where-Object { $_.CommandLine -like '*jarvis_pc.py*' } | Select-Object ProcessId,Name,CreationDate | Format-List; Get-CimInstance Win32_Process | Where-Object { $_.CommandLine -like '*jarvis_pc.py*' -and $_.Name -notlike 'powershell*' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }" >> diag.txt 2>&1
timeout /t 2 /nobreak >nul
set PYTHONUNBUFFERED=1
set PYTHONIOENCODING=utf-8
start "Claude me ouve (teste)" /min cmd /c "venv\Scripts\python.exe jarvis_pc.py > run.txt 2>&1"
