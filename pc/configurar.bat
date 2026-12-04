@echo off
chcp 65001 >nul
cd /d "%~dp0"
call venv\Scripts\activate.bat
python -c "import json,getpass,pathlib;p=pathlib.Path('config.json');c=json.loads(p.read_text('utf-8')) if p.exists() else {};k=input('Cole a chave da Anthropic (sk-ant-...) com o botao direito e aperte Enter: ').strip();c['anthropic_key']=k or c.get('anthropic_key','');print('Chave salva.' if k.startswith('sk-ant-') else 'ATENCAO: a chave nao comeca com sk-ant-. Confira.');c['secret']=input('Palavra secreta para acoes serias (Enter para nenhuma): ').strip();c.setdefault('model','claude-sonnet-5-5');p.write_text(json.dumps(c,ensure_ascii=False,indent=2),'utf-8');print('Salvo.')"
pause
