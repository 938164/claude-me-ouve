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
echo [1/4] Criando o ambiente do Python (1 a 3 minutos, sem mensagens)...
if not exist venv\Scripts\activate.bat python -m venv venv
call venv\Scripts\activate.bat
echo [2/4] Instalando as bibliotecas...
python -m pip install --no-cache-dir --upgrade pip
pip install --no-cache-dir -r requirements.txt
if errorlevel 1 (
  echo.
  echo ERRO ao instalar as bibliotecas. Tire um print desta janela e mande para o Claude.
  pause
  exit /b
)
echo [3/4] Modelo de voz...
if not exist model-pt (
  echo Baixando o modelo de voz em portugues...
  powershell -NoProfile -Command "Invoke-WebRequest https://alphacephei.com/vosk/models/vosk-model-small-pt-0.3.zip -OutFile model.zip; Expand-Archive model.zip -DestinationPath . -Force; Rename-Item vosk-model-small-pt-0.3 model-pt; Remove-Item model.zip"
)
echo [4/4] Configuracao...
if not exist config.json call configurar.bat
powershell -NoProfile -Command "$s=(New-Object -ComObject WScript.Shell).CreateShortcut([Environment]::GetFolderPath('Desktop')+'\Claude me ouve.lnk'); $s.TargetPath='%~dp0iniciar.bat'; $s.WorkingDirectory='%~dp0'; $s.Save()"
echo.
echo Pronto! Use o atalho "Claude me ouve" na area de trabalho.
pause
