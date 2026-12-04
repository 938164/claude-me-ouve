@echo off
chcp 65001 >nul
cd /d "%~dp0"
echo === Claude, me ouve? - instalacao ===
where python >nul 2>nul
if errorlevel 1 (
  echo Instalando o Python...
  winget install -e --id Python.Python.3.12 --accept-package-agreements --accept-source-agreements
  echo.
  echo Feche esta janela e rode instalar.bat de novo.
  pause
  exit /b
)
if not exist venv python -m venv venv
call venv\Scripts\activate.bat
python -m pip install --upgrade pip
pip install -r requirements.txt
if not exist model-pt (
  echo Baixando o modelo de voz em portugues...
  powershell -NoProfile -Command "Invoke-WebRequest https://alphacephei.com/vosk/models/vosk-model-small-pt-0.3.zip -OutFile model.zip; Expand-Archive model.zip -DestinationPath . -Force; Rename-Item vosk-model-small-pt-0.3 model-pt; Remove-Item model.zip"
)
if not exist config.json call configurar.bat
powershell -NoProfile -Command "$s=(New-Object -ComObject WScript.Shell).CreateShortcut([Environment]::GetFolderPath('Desktop')+'\Claude me ouve.lnk'); $s.TargetPath='%~dp0iniciar.bat'; $s.WorkingDirectory='%~dp0'; $s.Save()"
echo.
echo Pronto! Use o atalho "Claude me ouve" na area de trabalho.
pause
