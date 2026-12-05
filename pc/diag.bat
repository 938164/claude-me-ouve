@echo off
cd /d "%~dp0"
echo %date% %time% > diag.txt
powershell -NoProfile -Command "Get-CimInstance Win32_Process | Where-Object { $_.CommandLine -like '*jarvis_pc.py*' } | Select-Object ProcessId,Name,CommandLine | Format-List" >> diag.txt 2>&1
venv\Scripts\python.exe -c "import jarvis_pc; print('import ok')" >> diag.txt 2>&1
