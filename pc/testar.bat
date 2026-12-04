@echo off
chcp 65001 >nul
cd /d "%~dp0"
echo Abrindo o Claude, me ouve? com as mensagens visiveis. Se der erro, tire um print.
venv\Scripts\python.exe jarvis_pc.py
pause
