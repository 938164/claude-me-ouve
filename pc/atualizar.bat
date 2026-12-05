@echo off
chcp 65001 >nul
cd /d "%~dp0"
echo === Claude, me ouve? - atualizando ===
echo Fechando o Claude que esta aberto...
venv\Scripts\python.exe jarvis_pc.py --sair >nul 2>nul
taskkill /fi "WINDOWTITLE eq Claude, me ouve?" /f >nul 2>nul
echo Instalando o ouvido reforcado (Whisper). Leva alguns minutos, sem mensagens...
venv\Scripts\python.exe -m pip install --no-cache-dir -q faster-whisper
if errorlevel 1 (
  echo.
  echo ERRO ao instalar. Tire um print desta janela e mande para o Claude.
  pause
  exit /b
)
echo Ligando o Claude em segundo plano...
start "" venv\Scripts\pythonw.exe jarvis_pc.py --janela
echo.
echo Pronto! A janelinha abre so desta vez. Na primeira vez ele baixa uns 500 MB do ouvido novo.
echo Quando aparecer "Ouvido reforcado pronto", pode fechar a janelinha no X: ele continua ligado escondido.
pause
