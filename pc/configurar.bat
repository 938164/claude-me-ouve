@echo off
chcp 65001 >nul
cd /d "%~dp0"
call venv\Scripts\activate.bat
python -c "import json,getpass,pathlib;p=pathlib.Path('config.json');c=json.loads(p.read_text('utf-8')) if p.exists() else {};k=getpass.getpass('Cole a chave da Anthropic (sk-ant-...) e aperte Enter (nao aparece na tela): ').strip();c['anthropic_key']=k or c.get('anthropic_key','');c['secret']=input('Palavra secreta para acoes serias (Enter para nenhuma): ').strip();c.setdefault('model','claude-sonnet-5-5');p.write_text(json.dumps(c,ensure_ascii=False,indent=2),'utf-8');print('Salvo.')"
pause
