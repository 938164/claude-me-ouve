"""
Claude, me ouve? - versão para o computador (Windows).

Fica ouvindo "me ouve". Quando ouve, responde por voz, escuta o pedido e o Claude
controla o computador (vê a tela, clica, digita, abre programas) até terminar.
Se o Lucas falar enquanto ele fala ou trabalha, ele para e escuta.
"""
import asyncio
import base64
import io
import json
import os
import queue
import re
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unicodedata
import webbrowser
from datetime import datetime
from pathlib import Path

import anthropic
import edge_tts
import mss
import numpy as np
import pyautogui
import pygame
import pyperclip
import sounddevice as sd
import speech_recognition as sr
import tkinter as tk
from PIL import Image
from vosk import KaldiRecognizer, Model, SetLogLevel

BASE = Path(__file__).resolve().parent
CONFIG = BASE / "config.json"
MODEL_DIR = BASE / "model-pt"
RATE = 16000
VOICE = "pt-BR-AntonioNeural"
pyautogui.FAILSAFE = True          # mouse no canto superior esquerdo = parada de emergência
SetLogLevel(-1)


def load_config():
    cfg = {"anthropic_key": "", "secret": "", "model": "claude-sonnet-5-5",
           "janela": False, "ligar_com_windows": True, "whisper_modelo": "small",
           "limite_por_pedido_usd": 0.20, "max_passos": 30, "esforco": "low"}
    if CONFIG.exists():
        cfg.update(json.loads(CONFIG.read_text(encoding="utf-8")))
    return cfg


def norm(s: str) -> str:
    s = unicodedata.normalize("NFD", s.lower())
    s = "".join(c for c in s if unicodedata.category(c) != "Mn")
    return re.sub(r"\s+", " ", re.sub(r"[^a-z0-9 ]", " ", s)).strip()


WAKE = re.compile(r"\b(claud\w*|clau\w*|clod\w*)\b|\b(me|mi|ma|meu)? ?(ouve|ouvi|houve|ouvem|ouvir|ouca|escuta)\b")
BYE = re.compile(r"\b(tchau|ate mais|ate logo|e so isso|era so isso|pode descansar|valeu claude|obrigado claude)\b")
STOP_WORDS = {"para", "pare", "espera", "chega", "calma", "cancela", "nao"}
# Só estas frases para acordar: o reconhecedor offline fica muito mais certeiro com lista fechada.
WAKE_GRAMMAR = ["claude me ouve", "claudio me ouve", "claudia me ouve", "cláudio me ouve", "cláudia me ouve",
                "me ouve", "claude", "claudio", "cláudio", "claudia", "cláudia", "[unk]"]
WAKE_HIT = re.compile(r"\b(me ouve|claud\w* me|claud\w* ouve)\b")
WAKE_MAYBE = re.compile(r"claud|ouve")
WAKE_CONFIRM = re.compile(r"\b(claud\w*|clod\w*|cloud\w*)\b|\bme (ouve|ouvi|houve|escuta)")
PORT = 47613   # porta local: garante um só Claude ligado e recebe "sair"/"mostrar"


def beep():
    try:
        import winsound
        winsound.Beep(880, 120)
    except Exception:
        pass


# ---------------------------------------------------------------- janela
class Window:
    """Janelinha sempre por cima mostrando o estado e a conversa."""

    def __init__(self, show=False):
        self.root = tk.Tk()
        self.root.title("Claude, me ouve?")
        self.root.protocol("WM_DELETE_WINDOW", self.root.withdraw)   # o X só esconde; ele continua ligado
        if not show:
            self.root.withdraw()
        self.root.attributes("-topmost", True)
        self.root.configure(bg="#121110")
        w, h = 420, 340
        sw = self.root.winfo_screenwidth()
        self.root.geometry(f"{w}x{h}+{sw - w - 20}+40")
        self.status = tk.Label(self.root, text="Ligando…", fg="#d97757", bg="#121110", font=("Segoe UI", 14, "bold"), anchor="w")
        self.status.pack(fill="x", padx=12, pady=(10, 4))
        self.heard = tk.Label(self.root, text="", fg="#a39a90", bg="#121110", font=("Segoe UI", 9), anchor="w")
        self.heard.pack(fill="x", padx=12)
        self.wake_now = threading.Event()
        tk.Button(self.root, text="Falar agora", command=self.wake_now.set, bg="#d97757", fg="white", bd=0,
                  font=("Segoe UI", 10, "bold")).pack(fill="x", padx=12, pady=4)
        self.typed = queue.Queue()     # comandos digitados (texto em vez de voz)
        self.entry = tk.Entry(self.root, bg="#1c1a18", fg="#f2ede6", insertbackground="#f2ede6", font=("Segoe UI", 11), bd=0)
        self.entry.pack(fill="x", padx=12, pady=(2, 6), ipady=5)
        self.entry.insert(0, "Digite um comando e aperte Enter")
        self.entry.bind("<FocusIn>", lambda e: self.entry.get().startswith("Digite um comando") and self.entry.delete(0, "end"))
        self.entry.bind("<Return>", self._send_typed)
        self.log = tk.Text(self.root, bg="#1c1a18", fg="#f2ede6", font=("Segoe UI", 10), wrap="word", height=8, bd=0)
        self.log.pack(fill="both", expand=True, padx=12, pady=(0, 10))
        self.q = queue.Queue()
        self.root.after(100, self._pump)

    def _pump(self):
        while not self.q.empty():
            kind, text = self.q.get()
            if kind == "status":
                self.status.config(text=text)
            elif kind == "heard":
                self.heard.config(text=text)
            elif kind == "cmd":
                if text == "sair":
                    self.root.destroy()
                    os._exit(0)
                if text == "mostrar":
                    self.root.deiconify(); self.root.lift()
                    self.entry.focus_force()
            else:
                self.log.insert("end", text + "\n")
                self.log.see("end")
        self.root.after(100, self._pump)

    def _send_typed(self, _=None):
        t = self.entry.get().strip()
        if t and not t.startswith("Digite um comando"):
            self.typed.put(t)
            self.entry.delete(0, "end")

    def set_status(self, t):
        self.q.put(("status", t))

    def command(self, c):
        self.q.put(("cmd", c))

    def set_heard(self, t):
        self.q.put(("heard", t))

    def add(self, t):
        try:
            print(t)
        except Exception:
            pass
        try:
            with open(BASE / "log.txt", "a", encoding="utf-8") as f:
                f.write(f"{datetime.now():%d/%m %H:%M:%S} {t}\n")
        except Exception:
            pass
        self.q.put(("log", t))


# ---------------------------------------------------------------- áudio
class Ears:
    """Um único fluxo do microfone; quem estiver ouvindo pega os pedaços da fila."""

    def __init__(self, device=None):
        self.q = queue.Queue()
        self.name = sd.query_devices(device if device is not None else sd.default.device[0])["name"]
        self.noise = 150.0   # ruído de fundo (média absoluta), aprende sozinho
        self.stream = sd.RawInputStream(samplerate=RATE, blocksize=4000, dtype="int16", channels=1, device=device,
                                        callback=self._cb)
        self.stream.start()

    def _cb(self, data, n, t, s):
        b = bytes(data)
        lvl = float(np.abs(np.frombuffer(b, np.int16)).mean())
        # desce rápido quando fica quieto, sobe devagar quando tem barulho constante
        self.noise = self.noise * 0.6 + lvl * 0.4 if lvl < self.noise else self.noise + (lvl - self.noise) * 0.01
        self.q.put(b)

    def speech_limit(self):
        return max(self.noise * 1.8, 45.0)   # pega voz baixinha

    def drain(self):
        while not self.q.empty():
            self.q.get_nowait()


class Mouth:
    """Fala com voz neural (edge-tts) e pode ser interrompida."""

    def __init__(self):
        pygame.mixer.init()
        self.spoken = set()

    def speak(self, text: str, interrupted) -> bool:
        """Fala o texto. Devolve False se foi interrompido."""
        self.spoken |= set(norm(text).split())
        f = Path(tempfile.gettempdir()) / f"jarvis_{time.time_ns()}.mp3"
        asyncio.run(edge_tts.Communicate(text, VOICE, rate="+8%").save(str(f)))
        pygame.mixer.music.load(str(f))
        pygame.mixer.music.play()
        while pygame.mixer.music.get_busy():
            if interrupted():
                pygame.mixer.music.stop()
                return False
            time.sleep(0.05)
        try:
            pygame.mixer.music.unload(); f.unlink()
        except Exception:
            pass
        return True


# ---------------------------------------------------------------- telas (o jogo fica na dele)
GAME_EXES = ("blackdesert64.exe", "blackdesert32.exe", "blackdesert.exe")
BROWSER_EXES = ("msedge.exe", "chrome.exe", "firefox.exe", "opera.exe", "brave.exe")


def windows_of(exes):
    """Janelas visíveis dos programas pedidos: [(hwnd, exe, (l, t, r, b))]."""
    if os.name != "nt":
        return []
    import ctypes
    from ctypes import wintypes
    u32, k32 = ctypes.windll.user32, ctypes.windll.kernel32
    out = []

    def cb(hwnd, _):
        if not u32.IsWindowVisible(hwnd) or u32.IsIconic(hwnd):
            return True
        pid = wintypes.DWORD()
        u32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        h = k32.OpenProcess(0x1000, False, pid.value)
        if not h:
            return True
        buf, n = ctypes.create_unicode_buffer(520), wintypes.DWORD(520)
        ok = k32.QueryFullProcessImageNameW(h, 0, buf, ctypes.byref(n))
        k32.CloseHandle(h)
        exe = os.path.basename(buf.value).lower() if ok else ""
        if exe in exes:
            r = wintypes.RECT()
            u32.GetWindowRect(hwnd, ctypes.byref(r))
            if r.right - r.left > 200 and r.bottom - r.top > 150:
                out.append((hwnd, exe, (r.left, r.top, r.right, r.bottom)))
        return True

    proc = ctypes.WINFUNCTYPE(ctypes.c_bool, wintypes.HWND, wintypes.LPARAM)(cb)
    u32.EnumWindows(proc, 0)
    return out


def monitor_of(rect, mons):
    cx, cy = (rect[0] + rect[2]) // 2, (rect[1] + rect[3]) // 2
    for i, m in enumerate(mons):
        if m["left"] <= cx < m["left"] + m["width"] and m["top"] <= cy < m["top"] + m["height"]:
            return i
    return None


# ---------------------------------------------------------------- ferramentas do computador
class Computer:
    def __init__(self, cfg, ui):
        self.cfg, self.ui = cfg, ui
        self.authorized = False
        self.end_requested = False
        self.pick_screen()

    def pick_screen(self):
        """Escolhe a tela de trabalho: a principal, a não ser que o jogo esteja nela. Nunca a tela do jogo."""
        with mss.mss() as m:
            mons = m.monitors[1:]
        game = {monitor_of(r, mons) for _, _, r in windows_of(GAME_EXES)} - {None}
        want = self.cfg.get("tela_trabalho")          # opcional: número da tela (1, 2, 3...)
        order = sorted(range(len(mons)), key=lambda i: (not (mons[i]["left"] == 0 and mons[i]["top"] == 0), i))
        if isinstance(want, int) and 1 <= want <= len(mons):
            order.insert(0, want - 1)
        free = [i for i in order if i not in game] or order
        self.mons, self.game_mons, self.idx = mons, game, free[0]
        self.mon = mons[self.idx]
        self.w, self.h = self.mon["width"], self.mon["height"]
        self.scale = min(1.0, 1024 / self.w)     # screenshots em até 1024px de largura (mais barato)
        self.ui.add(f"🖥 Trabalhando na tela {self.idx + 1} de {len(mons)}" + (f" (jogo na tela {', '.join(str(g + 1) for g in sorted(game))})" if game else ""))

    def bring_browser_here(self):
        """Se o navegador abriu na tela do jogo (ou fora da tela de trabalho), traz para a tela de trabalho."""
        if os.name != "nt":
            return
        import ctypes
        u32 = ctypes.windll.user32
        for hwnd, exe, r in windows_of(BROWSER_EXES):
            if monitor_of(r, self.mons) != self.idx:
                u32.ShowWindow(hwnd, 9)                                  # restaura
                u32.SetWindowPos(hwnd, 0, self.mon["left"] + 40, self.mon["top"] + 40,
                                 max(800, self.w - 80), max(600, self.h - 80), 0x0040)
                u32.ShowWindow(hwnd, 3)                                  # maximiza na tela certa
                u32.SetForegroundWindow(hwnd)

    def custom_tools(self):
        return [
            {"name": "abrir", "description": "Abre um programa, arquivo, pasta ou site no Windows. Exemplos: 'notepad', 'calc', 'chrome', 'explorer', 'C:\\\\Users', 'https://youtube.com', 'spotify:'.",
             "input_schema": {"type": "object", "properties": {"alvo": {"type": "string"}}, "required": ["alvo"]}},
            {"name": "powershell", "description": "Roda um comando no PowerShell e devolve a saída. Para coisas que são mais fáceis por comando (listar arquivos, mover, informações do sistema). Ação sensível se apagar, instalar, desligar ou mexer em configurações.",
             "input_schema": {"type": "object", "properties": {"comando": {"type": "string"}, "sensivel": {"type": "boolean", "description": "true se apaga, instala, desliga, envia algo ou muda configurações"}}, "required": ["comando", "sensivel"]}},
            {"name": "acao_sensivel", "description": "Chame ANTES de qualquer clique ou tecla que envia mensagem/e-mail, paga, compra, apaga, publica ou confirma algo importante. Se liberado, prossiga; se bloqueado, pergunte ao Lucas.",
             "input_schema": {"type": "object", "properties": {"o_que": {"type": "string"}}, "required": ["o_que"]}},
            {"name": "encerrar_conversa", "description": "Use quando o Lucas se despedir.",
             "input_schema": {"type": "object", "properties": {}}},
        ]

    def blocked(self, what):
        if not self.cfg["secret"] or self.authorized:
            return None
        return (f"BLOQUEADO: '{what}' é sensível. Pergunte ao Lucas, curto, se pode e peça a palavra secreta. "
                "Não diga qual é a palavra.")

    # --- membros do computer toolset
    def screenshot_b64(self, region=None):
        with mss.mss() as m:
            raw = m.grab(self.mon)
        img = Image.frombytes("RGB", raw.size, raw.bgra, "raw", "BGRX")
        if region:
            x0, y0, x1, y1 = [int(v / self.scale) for v in region]
            img = img.crop((x0, y0, x1, y1))
            img.thumbnail((1280, 1280))
        else:
            img = img.resize((int(self.w * self.scale), int(self.h * self.scale)))
        buf = io.BytesIO()
        img.save(buf, "PNG")
        return base64.b64encode(buf.getvalue()).decode()

    def xy(self, c):
        return self.mon["left"] + int(c[0] / self.scale), self.mon["top"] + int(c[1] / self.scale)

    def mods(self, text):
        return [k.strip().replace("super", "win") for k in text.split("+")] if text else []

    def run_member(self, name, inp):
        """Executa um membro do computer toolset. Devolve conteúdo do tool_result."""
        if name in ("screenshot", "zoom"):
            data = self.screenshot_b64(inp.get("region") if name == "zoom" else None)
            return [{"type": "image", "source": {"type": "base64", "media_type": "image/png", "data": data}}]
        if name in ("left_click", "right_click", "middle_click", "double_click", "triple_click"):
            if inp.get("coordinate"):
                pyautogui.moveTo(*self.xy(inp["coordinate"]))
            btn = {"right_click": "right", "middle_click": "middle"}.get(name, "left")
            clicks = {"double_click": 2, "triple_click": 3}.get(name, 1)
            mods = self.mods(inp.get("text"))
            for k in mods: pyautogui.keyDown(k)
            pyautogui.click(button=btn, clicks=clicks, interval=0.08)
            for k in reversed(mods): pyautogui.keyUp(k)
        elif name == "left_click_drag":
            pyautogui.moveTo(*self.xy(inp["start_coordinate"]))
            pyautogui.dragTo(*self.xy(inp["coordinate"]), duration=0.4)
        elif name == "mouse_move":
            pyautogui.moveTo(*self.xy(inp["coordinate"]))
        elif name == "left_mouse_down":
            pyautogui.mouseDown()
        elif name == "left_mouse_up":
            pyautogui.mouseUp()
        elif name == "cursor_position":
            x, y = pyautogui.position()
            return f"x={int((x - self.mon['left']) * self.scale)}, y={int((y - self.mon['top']) * self.scale)}"
        elif name == "scroll":
            if inp.get("coordinate"):
                pyautogui.moveTo(*self.xy(inp["coordinate"]))
            n = int(inp.get("scroll_amount", 3))
            d = inp.get("scroll_direction", "down")
            if d in ("up", "down"):
                pyautogui.scroll(120 * n if d == "up" else -120 * n)
            else:
                pyautogui.hscroll(120 * n if d == "right" else -120 * n)
        elif name == "type":
            pyperclip.copy(inp["text"])           # cola pela área de transferência: funciona com acentos
            pyautogui.hotkey("ctrl", "v")
        elif name == "key":
            keys = [self._key(k) for k in inp["text"].split("+")]
            for _ in range(int(inp.get("repeat", 1))):
                pyautogui.hotkey(*keys)
        elif name == "hold_key":
            keys = [self._key(k) for k in inp["text"].split("+")]
            for k in keys: pyautogui.keyDown(k)
            time.sleep(min(float(inp.get("duration", 1)), 10))
            for k in reversed(keys): pyautogui.keyUp(k)
        elif name == "wait":
            time.sleep(min(float(inp.get("duration", 1)), 10))
        else:
            return f"Ação {name} não suportada."
        time.sleep(0.35)
        return "OK"

    @staticmethod
    def _key(k):
        k = k.strip()
        m = {"Return": "enter", "Enter": "enter", "Escape": "esc", "BackSpace": "backspace", "Delete": "delete",
             "Tab": "tab", "space": "space", "super": "win", "Super_L": "win", "cmd": "win", "Page_Down": "pagedown",
             "Page_Up": "pageup", "Up": "up", "Down": "down", "Left": "left", "Right": "right", "Home": "home", "End": "end"}
        return m.get(k, k.lower())

    def run_custom(self, name, inp):
        if name == "abrir":
            alvo = inp["alvo"]
            try:
                if alvo.startswith(("http://", "https://")):
                    webbrowser.open(alvo)
                else:
                    os.startfile(alvo) if os.path.exists(alvo) else subprocess.Popen(f'start "" "{alvo}"', shell=True)
                time.sleep(2.5)
                self.bring_browser_here()
                time.sleep(0.5)
                return f"Abri {alvo}."
            except Exception as e:
                return f"Não consegui abrir: {e}"
        if name == "powershell":
            if inp.get("sensivel"):
                b = self.blocked("comando: " + inp["comando"][:60])
                if b: return b
            try:
                r = subprocess.run(["powershell", "-NoProfile", "-Command", inp["comando"]], capture_output=True,
                                   text=True, timeout=300, encoding="utf-8", errors="replace")
                return (r.stdout + r.stderr).strip()[:4000] or "(sem saída)"
            except Exception as e:
                return f"Erro: {e}"
        if name == "acao_sensivel":
            return self.blocked(inp["o_que"]) or "LIBERADO: pode fazer."
        if name == "encerrar_conversa":
            self.end_requested = True
            return "ok"
        return "Ferramenta desconhecida."


# ---------------------------------------------------------------- cérebro
SYSTEM = """Você é o Claude, o Jarvis pessoal do Lucas no computador Windows dele. Ele fala, você FAZ.
Você controla o computador: vê a tela (screenshot), clica, digita, usa atalhos, rola, abre programas e sites, e roda PowerShell.

Como agir:
- Faça a tarefa inteira, do começo ao fim. Nunca diga "não posso" sem tentar.
- Seja econômico: cada screenshot custa dinheiro. Use o menor número de passos. Tarefa simples (abrir site, programa ou aba) = chame abrir ou um atalho e pronto, sem screenshot.
- Só tire screenshot quando precisar mesmo ver a tela (clicar em algo, ler algo, conferir um envio).
- O PC tem 3 telas. Você vê e trabalha só na tela de trabalho. A tela 3 é do jogo Black Desert, que fica rodando sozinho: nunca clique nele, nunca use Alt+Tab, Win+D, Win+M nem minimize o jogo. Se o jogo aparecer no screenshot, use abrir de novo (o programa traz o navegador para a tela de trabalho).
- Prefira atalhos e o menu Iniciar (tecla super, digitar o nome, Enter). Para sites, use abrir com o endereço. Nova aba: ctrl+t.
- Ações sensíveis (enviar mensagem ou e-mail, pagar, comprar, apagar, publicar, confirmar algo importante, instalar, desligar): chame acao_sensivel antes. Se vier BLOQUEADO, pergunte curto, tipo "Pronto para enviar. Posso? Qual a palavra secreta?" e pare. Quando o Lucas disser a palavra, o sistema libera e você continua (tire um screenshot e siga). Nunca diga qual é a palavra.

Como falar (tudo é lido em voz alta):
- Português do Brasil, natural, sem markdown, listas ou emojis.
- Jogo curto: 1 frase, no máximo 2. Ao terminar, diga só o resultado.
- Ele pode te interromper a qualquer momento.
- Projetos: quando ele quiser começar um projeto, diga "Lucas, estou abrindo o projeto tal" e proponha o primeiro passo.
- Se ele se despedir, responda curto e chame encerrar_conversa."""


REMOTE_RULES = """

ESTA TAREFA VEIO PELO CHAT (o Lucas não está olhando a tela nem vai responder):
- Não faça perguntas nem espere decisão: decida sozinho e termine a tarefa.
- Se algo antigo atrapalhar (um pedido de aprovação velho, um pop-up, a tela no lugar errado), resolva: rejeite ou feche o que for antigo e siga.
- Só diga que fez algo se uma ferramenta mostrou o resultado (ex.: o powershell listou o arquivo). Se não conseguiu, diga claramente o que faltou.
- Não comente pedidos anteriores: cada tarefa é independente."""


PRICES = {"haiku": (0.10, 0.50), "sonnet": (2.0, 10.0), "opus": (4.0, 20.0)}   # US$ por milhão de tokens


def cost(model, u):
    pin, pout = next((v for k, v in PRICES.items() if k in model), PRICES["sonnet"])
    cin = (u.input_tokens or 0) + (getattr(u, "cache_creation_input_tokens", 0) or 0) * 1.25 \
        + (getattr(u, "cache_read_input_tokens", 0) or 0) * 0.1
    return (cin * pin + (u.output_tokens or 0) * pout) / 1e6


class Brain:
    def __init__(self, cfg, pc: Computer, ui: Window):
        self.cfg, self.pc, self.ui = cfg, pc, ui
        self.client = anthropic.Anthropic(api_key=cfg["anthropic_key"] or None)
        self.history = []          # [(role, texto)] das conversas anteriores
        self.cancel = False
        self.tools = [{"type": "computer_toolset_20260801"}] + pc.custom_tools()

    def ask(self, text, say_interim, remote=False):
        self.cancel = False
        if remote:
            # tarefa da fila/chat: começa do zero, sem misturar com pedidos anteriores
            hist = [("user", text)]
        else:
            self.history.append(("user", text))
            hist = self.history[-30:]
        msgs = []
        used = []
        for role, t in hist:
            if msgs and msgs[-1]["role"] == role:
                msgs[-1]["content"] += "\n" + t
            else:
                msgs.append({"role": role, "content": t})
        while msgs and msgs[0]["role"] != "user":
            msgs.pop(0)
        try:
            self.pc.pick_screen()      # o jogo pode ter mudado de tela
        except Exception as e:
            self.ui.add(f"⚠ Telas: {e}")
        system = SYSTEM + (REMOTE_RULES if remote else "") + f"\nAgora é {datetime.now():%A, %d/%m/%Y %H:%M}. Tela: {int(self.pc.w * self.pc.scale)}x{int(self.pc.h * self.pc.scale)} px."
        final = ""
        spent, limit = 0.0, float(self.cfg.get("limite_por_pedido_usd", 0.15))
        for _ in range(int(self.cfg.get("max_passos", 30))):
            if self.cancel:
                return ""
            extra = {}
            if "sonnet" in self.cfg["model"] or "opus" in self.cfg["model"]:
                extra = {"betas": ["server-side-fallback-2026-07-01"], "fallbacks": "default"}   # Haiku não aceita
            resp = self.client.beta.messages.create(
                model=self.cfg["model"],
                max_tokens=16000,
                **extra,
                cache_control={"type": "ephemeral"},    # reaproveita o que já foi enviado: bem mais barato
                output_config={"effort": self.cfg.get("esforco", "low")},
                system=system,
                tools=self.tools,
                messages=msgs,
            )
            spent += cost(self.cfg["model"], resp.usage)
            if self.cancel:
                return ""
            if resp.stop_reason == "refusal":
                final = "Não posso fazer isso."
                break
            results, said = [], []
            for b in resp.content:
                if b.type == "text":
                    said.append(b.text)
                elif b.type == "tool_use":
                    if said:
                        say_interim(" ".join(said)); said = []
                    if self.cancel:
                        return ""
                    toolset = getattr(b, "toolset_name", None)
                    try:
                        out = self.pc.run_member(b.name, b.input) if toolset == "computer" else self.pc.run_custom(b.name, b.input)
                    except Exception as e:
                        out = f"Erro: {e}"
                    self.ui.add(f"⚙ {b.name} {json.dumps(b.input, ensure_ascii=False)[:80]}")
                    used.append(b.name)
                    r = {"type": "tool_result", "tool_use_id": b.id, "content": out}
                    if toolset:
                        r["toolset_name"] = toolset
                    results.append(r)
            final = " ".join(said).strip()
            if resp.stop_reason != "tool_use" or not results:
                break
            if spent >= limit:
                final = f"Parei para não gastar demais: esse pedido já custou {spent * 100:.0f} centavos de dólar."
                break
            msgs.append({"role": "assistant", "content": resp.content})   # sem editar nada: só acrescenta
            msgs.append({"role": "user", "content": results})
        final = final or "Feito."
        self.ui.add(f"💲 Esse pedido custou US$ {spent:.4f}")
        acts = f" [ações feitas de verdade: {', '.join(used)}]" if used else " [nenhuma ação no computador]"
        if remote:
            self.history.append(("user", "(tarefa recebida pelo chat) " + text[:300]))
        self.history.append(("assistant", final + acts))
        return final


# ---------------------------------------------------------------- ciclo principal
class Jarvis:
    def __init__(self, ui: Window):
        self.ui = ui
        self.cfg = load_config()
        if not self.cfg["anthropic_key"] and not os.environ.get("ANTHROPIC_API_KEY"):
            ui.set_status("Falta a chave: rode configurar.bat")
            raise SystemExit
        self.remote = queue.Queue()      # pedidos que chegam por arquivo (do Claude no chat)
        self.remote_busy = False
        self.items, self.tries = {}, {}  # item da fila -> nome do arquivo / tentativas
        self.state = "ligando: modelo de voz"
        threading.Thread(target=self.watch_requests, daemon=True).start()
        self.phone = set()
        threading.Thread(target=self.ponte, daemon=True).start()
        self.model = Model(str(MODEL_DIR))
        self.state = "ligando: microfone"
        self.ears = Ears(self.cfg.get("mic"))
        ui.add("🎤 Microfone: " + self.ears.name)
        self.whisper = None
        threading.Thread(target=self.load_whisper, daemon=True).start()
        self.state = "ligando: voz"
        self.mouth = Mouth()
        self.state = "ligando: tela"
        self.pc = Computer(self.cfg, ui)
        self.brain = Brain(self.cfg, self.pc, ui)
        self.auth_left = 0
        self.state = "pronto"
        self.interrupt_flag = threading.Event()
        self.barge_on = threading.Event()
        threading.Thread(target=self.barge_watch, daemon=True).start()

    def watch_requests(self):
        """Pedido à distância: quem escrever pedido.txt na pasta acorda o Claude com esse pedido.
        A resposta vai para resposta.txt. status.txt mostra que ele está ligado."""
        req, status = BASE / "pedido.txt", BASE / "status.txt"
        last, shown = 0.0, ""
        while True:
            try:
                if time.time() - last > 20 or shown != self.state:
                    shown = self.state
                    status.write_text(f"ligado {datetime.now():%d/%m %H:%M:%S} | {self.state} | modelo {self.cfg['model']}\n",
                                      encoding="utf-8")
                    last = time.time()
                fila = BASE / "fila"          # pedidos em fila: um por arquivo, feitos em ordem quando ele está livre
                if (not req.exists() and self.remote.empty() and self.state == "esperando" and fila.is_dir()
                        and not (fila / "PARAR.txt").exists()):
                    nxt = sorted(f for f in fila.glob("*.txt") if f.name != "PARAR.txt")
                    if nxt:
                        (fila / "feitos").mkdir(exist_ok=True)
                        self.items[nxt[0].read_text(encoding="utf-8-sig").strip()] = nxt[0].name
                        nxt[0].replace(req)
                        (fila / "feitos" / nxt[0].name).write_text(datetime.now().isoformat(), encoding="utf-8")
                if req.exists():
                    text = req.read_text(encoding="utf-8-sig").strip()
                    req.unlink()
                    if text:
                        self.remote.put(text)
                        self.ui.add("📨 Pedido pelo chat: " + text[:80])
            except Exception:
                pass
            time.sleep(1)

    def ponte(self):
        """Ponte com o Jarvis do celular pelo ntfy.sh: pedidos chegam em <código>-pc, respostas vão para <código>-cel."""
        import secrets, urllib.request
        code = self.cfg.get("ponte")
        if not code:
            code = "jarvis-" + secrets.token_hex(12)
            try:
                c = json.loads(CONFIG.read_text(encoding="utf-8")) if CONFIG.exists() else {}
                c["ponte"] = code
                CONFIG.write_text(json.dumps(c, ensure_ascii=False, indent=2), encoding="utf-8")
                self.cfg["ponte"] = code
            except Exception as e:
                self.ui.add(f"⚠ ponte: {e}")
                return
        (BASE / "ponte.txt").write_text(code + "\n", encoding="utf-8")
        since = str(int(time.time()))
        while True:
            try:
                with urllib.request.urlopen(f"https://ntfy.sh/{code}-pc/json?poll=1&since={since}", timeout=20) as r:
                    for line in r.read().decode("utf-8").splitlines():
                        o = json.loads(line)
                        if o.get("event") == "message":
                            since = o["id"]
                            t = (o.get("message") or "").strip()
                            secret = self.cfg.get("secret", "")
                            if secret and norm(secret) in norm(t):
                                t = re.sub(re.escape(secret), "", t, flags=re.I)   # pelo celular não vale a palavra secreta
                            if t:
                                self.phone.add(t)
                                self.remote.put(t)
                                self.ui.add("📱 Pedido do celular: " + t[:80])
            except Exception:
                pass
            time.sleep(5)

    def to_phone(self, text):
        import urllib.request
        try:
            req = urllib.request.Request(f"https://ntfy.sh/{self.cfg['ponte']}-cel", data=text.encode("utf-8"), method="POST")
            urllib.request.urlopen(req, timeout=15).close()
        except Exception as e:
            self.ui.add(f"⚠ Não consegui responder no celular: {e}")

    def check_item(self, text):
        """Item da fila com linhas "CONFERIR: caminho": se o arquivo não apareceu, tenta de novo uma vez; depois para a fila."""
        name = self.items.pop(text, None)
        paths = [l.split(":", 1)[1].strip() for l in text.splitlines() if l.upper().startswith("CONFERIR:")]
        missing = [p for p in paths if not os.path.exists(p)]
        if not name or not missing:
            return
        fila = BASE / "fila"
        key = name.lstrip("!")
        n = self.tries.get(key, 0) + 1
        self.tries[key] = n
        try:
            if n < 2:
                (fila / ("!" + name.lstrip("!"))).write_text(text, encoding="utf-8")
                self.ui.add(f"🔁 {name}: o arquivo não apareceu, vou tentar de novo")
            else:
                (fila / "PARAR.txt").write_text(f"{name} falhou 2 vezes: faltou {missing[0]}", encoding="utf-8")
                (fila / name.lstrip("!")).write_text(text, encoding="utf-8")
                self.ui.add(f"⛔ {name} falhou 2 vezes, parei a fila")
                self.answer_remote(name, "FALHOU 2 vezes; fila parada.")
        except Exception as e:
            self.ui.add(f"⚠ fila: {e}")

    def answer_remote(self, asked, reply):
        try:
            with open(BASE / "resposta.txt", "a", encoding="utf-8") as f:
                f.write(f"[{datetime.now():%d/%m %H:%M:%S}] {asked}\n -> {reply}\n")
        except Exception:
            pass

    def load_whisper(self):
        """Whisper roda no próprio PC e entende voz baixa muito melhor. Se não estiver instalado, usa o Google."""
        try:
            from faster_whisper import WhisperModel
        except Exception:
            self.ui.add("ℹ Ouvido reforçado não instalado (rode atualizar.bat). Usando o Google.")
            return
        name = self.cfg.get("whisper_modelo", "small")
        self.ui.add(f"⏳ Carregando o ouvido reforçado ({name}). Na 1ª vez baixa uns 500 MB…")
        try:
            self.whisper = WhisperModel(name, device="cpu", compute_type="int8",
                                        cpu_threads=max(2, (os.cpu_count() or 4) // 2),
                                        download_root=str(BASE / "whisper"))
            self.ui.add("👂 Ouvido reforçado pronto")
        except Exception as e:
            self.ui.add(f"⚠ Não deu para carregar o ouvido reforçado: {e}")

    def transcribe(self, raw: bytes, prompt="Lucas fala em português com o assistente Claude.") -> str:
        """Transforma o áudio em texto: Whisper local > Google > Vosk."""
        x = np.frombuffer(raw, np.int16).astype(np.float32)
        peak = float(np.percentile(np.abs(x), 99.5)) if len(x) else 0.0
        if peak > 0:
            x = x - x.mean()                                   # tira o chiado constante do microfone
            x = np.clip(x * min(30.0, 22000.0 / peak), -32767, 32767)   # aumenta a voz baixa
        if self.whisper is not None:
            try:
                segs, _ = self.whisper.transcribe(x / 32768.0, language="pt", beam_size=5,
                                                  condition_on_previous_text=False,
                                                  initial_prompt=prompt or None)
                return " ".join(s.text.strip() for s in segs if s.no_speech_prob < 0.85).strip()
            except Exception as e:
                self.ui.add(f"⚠ Whisper falhou ({type(e).__name__}), usando o Google")
        audio = sr.AudioData(x.astype(np.int16).tobytes(), RATE, 2)
        try:
            return sr.Recognizer().recognize_google(audio, language="pt-BR")
        except sr.UnknownValueError:
            return ""
        except Exception as e:
            self.ui.add(f"⚠ Google não respondeu ({type(e).__name__}), usando o offline")
            rec = KaldiRecognizer(self.model, RATE)
            rec.AcceptWaveform(raw)
            return json.loads(rec.FinalResult())["text"]

    # --- interrupção: enquanto fala ou trabalha, se o Lucas falar, para
    def barge_watch(self):
        """Para quando ouvir "Claude", uma palavra de parada, palavras novas (não eco) ou a voz dele acima do eco."""
        rec = KaldiRecognizer(self.model, RATE)
        while True:
            if not self.barge_on.is_set():
                time.sleep(0.05); rec.Reset(); baseline, loud, n = -1.0, 0, 0; continue
            try:
                data = self.ears.q.get(timeout=0.2)
            except queue.Empty:
                continue
            # 1) volume: cada bloco tem 250 ms
            rms = float(np.sqrt(np.mean(np.frombuffer(data, np.int16).astype(np.float64) ** 2)))
            n += 1
            if n <= 5:
                baseline = rms if baseline < 0 else max(baseline * 0.8 + rms * 0.2, baseline * 0.95)
            else:
                limit = max(baseline * 2.4, 300.0)
                if rms > limit:
                    loud += 1
                else:
                    loud, baseline = 0, baseline * 0.9 + rms * 0.1
                if loud >= 2 and not self.remote_busy:
                    self._fire("voz"); continue
            # 2) palavras
            txt = json.loads(rec.Result())["text"] if rec.AcceptWaveform(data) else json.loads(rec.PartialResult())["partial"]
            fresh = [w for w in norm(txt).split() if len(w) >= 3 and w not in self.mouth.spoken]
            called = any(w.startswith(("claud", "clod", "clau")) for w in fresh)
            if self.remote_busy:      # tarefa do chat: barulho e TV não interrompem, só "Claude" ou "para"
                if called or any(w in STOP_WORDS for w in fresh):
                    self._fire(txt)
            elif called or len(fresh) >= 2 or any(w in STOP_WORDS for w in fresh):
                self._fire(txt)

    def _fire(self, why):
        if self.barge_on.is_set():
            self.ui.add(f"✋ ({why})")
            self.interrupt_flag.set()
            self.brain.cancel = True
            self.barge_on.clear()

    def wait_wake(self):
        """Ouve em pedaços de fala. Se o offline já tem certeza, acorda; se só desconfia, confirma com o ouvido bom."""
        self.ui.set_status('Esperando: "Claude, me ouve?"')
        rec = KaldiRecognizer(self.model, RATE, json.dumps(WAKE_GRAMMAR, ensure_ascii=False))
        self.ears.drain()
        self.ui.wake_now.clear()
        seg, pre, words, in_speech, silence, last = [], [], "", False, 0.0, 0.0
        while True:
            if self.ui.wake_now.is_set() or not self.remote.empty() or not self.ui.typed.empty():
                return
            try:
                data = self.ears.q.get(timeout=0.2)
            except queue.Empty:
                continue
            level = float(np.abs(np.frombuffer(data, np.int16)).mean())
            limit = self.ears.speech_limit()
            final = rec.AcceptWaveform(data)
            txt = (json.loads(rec.Result())["text"] if final else json.loads(rec.PartialResult())["partial"])
            txt = txt.replace("[unk]", "").strip()
            if final and txt:
                words += " " + txt
            if time.time() - last > 0.3:
                self.ui.set_heard(f"mic {'|' * min(30, int(level / 30))}  ouvi: {txt[-50:]}")
                last = time.time()
            if txt and WAKE_HIT.search(norm(txt)):
                return
            if level > limit:
                in_speech, silence = True, 0.0
            elif in_speech:
                silence += 0.25
            if in_speech:
                seg.append(data)
            else:
                pre = (pre + [data])[-2:]
                words = words[-60:]
            if in_speech and (silence >= 0.75 or len(seg) >= 24):
                tail = json.loads(rec.FinalResult())["text"].replace("[unk]", "").strip()
                heard = norm(words + " " + tail)
                dur = len(seg) * 0.25
                if WAKE_HIT.search(heard):
                    return
                # com o Whisper (local, grátis) confere toda fala curta; com o Google, só quando o offline desconfia
                if 0.3 <= dur <= 4 and (self.whisper is not None or WAKE_MAYBE.search(heard)):
                    t = self.transcribe(b"".join(pre + seg), prompt="")   # sem dica, para não inventar o "Claude"
                    if t:
                        self.ui.add("👂 " + t)
                    if WAKE_CONFIRM.search(norm(t)):
                        return
                seg, pre, words, in_speech, silence = [], [], "", False, 0.0

    def listen(self, max_s=30, drain=True):
        """Grava até ele parar de falar e transcreve com o Google (melhor que o offline para frases)."""
        self.ui.set_status("Ouvindo…")
        if drain:
            self.ears.drain()
        beep()
        limit = self.ears.speech_limit()   # fixa o limite antes de ele falar
        chunks, prev, started, silence, t0 = [], None, False, 0.0, time.time()
        while time.time() - t0 < max_s:
            if not started and not self.ui.typed.empty():
                return ""           # ele digitou em vez de falar
            try:
                data = self.ears.q.get(timeout=0.25)
            except queue.Empty:
                continue
            level = float(np.abs(np.frombuffer(data, np.int16)).mean())
            self.ui.set_heard(f"mic {'|' * min(30, int(level / 30))}  (falando > {int(limit)})")
            if level > limit:
                if not started and prev:
                    chunks.append(prev)     # não corta o comecinho da frase
                started, silence = True, 0.0
            elif started:
                silence += 4000 / RATE
            if started:
                chunks.append(data)
            prev = data
            if started and silence > 1.6:          # deixa ele pensar no meio da frase
                break
            if not started and time.time() - t0 > 10:
                self.ui.add("🔇 Não ouvi nada")
                return ""
        if not chunks:
            return ""
        self.ui.set_status("Entendendo…")
        text = self.transcribe(b"".join(chunks))
        if not text:
            self.ui.add("❓ Ouvi, mas não entendi. Fala de novo.")
        return text

    def say(self, text):
        self.ui.add("🤖 " + text)
        self.ui.set_status("Falando… (fale para interromper)")
        self.interrupt_flag.clear()
        self.barge_on.set()
        ok = self.mouth.speak(text, self.interrupt_flag.is_set)
        self.barge_on.clear()
        return ok and not self.interrupt_flag.is_set()

    def run(self):
        while True:
            self.state = "esperando"
            self.wait_wake()
            self.state = "conversando"
            if self.remote.empty() and self.ui.typed.empty():
                self.ui.add("🔔 Chamado")
                self.say("Tô te ouvindo, Lucas.")
            misses = 0
            cut = False
            while True:
                remote = None
                if not self.remote.empty():
                    remote = text = self.remote.get()
                elif not self.ui.typed.empty():
                    text = self.ui.typed.get()
                    self.ui.add("⌨ " + text)
                else:
                    text = self.listen(drain=not cut)
                cut = False
                if not text and not self.ui.typed.empty():
                    continue
                if not text:
                    misses += 1
                    if misses >= 2:
                        self.ui.add("💤 Voltei a esperar você me chamar")
                        break
                    continue
                misses = 0
                raw = text
                secret = self.cfg.get("secret", "")
                if secret and norm(secret) in norm(raw):
                    self.pc.authorized, self.auth_left = True, 2
                    text = re.sub(re.escape(secret), "", raw, flags=re.I).strip() + " (o Lucas disse a palavra secreta certa: ações sensíveis liberadas)"
                    self.ui.add("🔓 Palavra secreta confirmada")
                self.ui.add("🗣 " + raw if text == raw else "🗣 (com palavra secreta)")
                if BYE.search(norm(raw)) and len(raw.split()) <= 6:
                    self.say("Beleza. É só chamar.")
                    break
                self.ui.set_status("Fazendo…")
                self.mouth.spoken = set()
                self.interrupt_flag.clear()
                self.barge_on.set()
                self.pc.end_requested = False
                self.remote_busy = bool(remote)
                try:
                    reply = self.brain.ask(text, lambda t: (self.ui.add("🤖 " + t), self.mouth.spoken.update(norm(t).split())),
                                           remote=bool(remote))
                except anthropic.AuthenticationError:
                    reply = "A chave da Anthropic não foi aceita. Rode o configurar de novo."
                except anthropic.RateLimitError:
                    reply = "Muitos pedidos seguidos. Espera um pouquinho."
                except anthropic.APIStatusError as e:
                    reply = f"Deu erro {e.status_code} ao falar com o Claude."
                except anthropic.APIConnectionError:
                    reply = "Estou sem internet."
                self.barge_on.clear()
                self.remote_busy = False
                if self.interrupt_flag.is_set():
                    self.ui.add("✋ Interrompido")
                    cut = True
                    continue
                self.auth_left -= 1
                if self.auth_left <= 0:
                    self.pc.authorized, self.auth_left = False, 0
                if remote:
                    self.answer_remote(remote, reply)
                    self.check_item(remote)
                    if remote in self.phone:
                        self.phone.discard(remote)
                        self.to_phone(reply)
                if not self.say(reply):
                    self.ui.add("✋ Interrompido")
                    cut = True
                    continue
                if self.pc.end_requested:
                    break


def send_cmd(cmd: str) -> bool:
    try:
        with socket.create_connection(("127.0.0.1", PORT), timeout=1) as c:
            c.sendall(cmd.encode())
        return True
    except OSError:
        return False


def serve_cmds(srv: socket.socket, ui: Window):
    while True:
        c, _ = srv.accept()
        with c:
            ui.command(c.recv(64).decode(errors="ignore").strip())


def shortcuts(cfg):
    """Liga junto com o Windows e cria os atalhos Mostrar / Desligar na área de trabalho."""
    if os.name != "nt":
        return
    pyw = BASE / "venv" / "Scripts" / "pythonw.exe"
    if not pyw.exists():
        pyw = Path(sys.executable).with_name("pythonw.exe")
    script = BASE / "jarvis_pc.py"
    startup = Path(os.environ.get("APPDATA", "")) / "Microsoft" / "Windows" / "Start Menu" / "Programs" / "Startup"
    items = [("Desktop", "Desligar Claude me ouve", "--sair"), ("Desktop", "Mostrar Claude me ouve", "--mostrar")]
    if cfg.get("ligar_com_windows", True):
        items.append((str(startup), "Claude me ouve", ""))
    elif (startup / "Claude me ouve.lnk").exists():
        (startup / "Claude me ouve.lnk").unlink()
    ps = []
    for folder, name, arg in items:
        where = "[Environment]::GetFolderPath('Desktop')" if folder == "Desktop" else f"'{folder}'"
        ps.append(f"$p={where}+'\\{name}.lnk'; if (!(Test-Path $p)) {{ $s=$w.CreateShortcut($p); "
                  f"$s.TargetPath='{pyw}'; $s.Arguments='\"{script}\" {arg}'.Trim(); $s.WorkingDirectory='{BASE}'; $s.Save() }}")
    cmd = "$w=New-Object -ComObject WScript.Shell; " + "; ".join(ps)
    enc = base64.b64encode(cmd.encode("utf-16-le")).decode()
    try:
        subprocess.run(["powershell", "-NoProfile", "-EncodedCommand", enc], creationflags=0x08000000, timeout=30)
    except Exception:
        pass


def main():
    arg = sys.argv[1] if len(sys.argv) > 1 else ""
    if arg in ("--sair", "--mostrar"):
        send_cmd(arg[2:])
        return
    srv = socket.socket()
    try:
        srv.bind(("127.0.0.1", PORT))
    except OSError:
        send_cmd("mostrar")    # já está ligado: só mostra a janelinha
        return
    srv.listen(4)
    cfg = load_config()
    ui = Window(show=bool(cfg.get("janela")) or arg == "--janela")
    threading.Thread(target=serve_cmds, args=(srv, ui), daemon=True).start()
    threading.Thread(target=shortcuts, args=(cfg,), daemon=True).start()

    def worker():
        try:
            Jarvis(ui).run()
        except SystemExit:
            ui.command("mostrar")
        except Exception as e:
            import traceback
            (BASE / "erro.txt").write_text(traceback.format_exc(), encoding="utf-8")
            ui.set_status("Erro: " + str(e)[:60])
            ui.add(repr(e))
            ui.command("mostrar")

    threading.Thread(target=worker, daemon=True).start()
    ui.root.mainloop()


if __name__ == "__main__":
    main()
