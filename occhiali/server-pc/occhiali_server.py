"""
Occhiali AI - server per il PC di casa (Windows).

Riceve dal telefono Android una domanda (testo) e una foto degli occhiali,
le passa al "cervello" scelto e rimanda la risposta.

  - "locale": il modello che hai caricato in LM Studio (es. Gemma 4 12B, che vede le immagini).
  - "claude": Claude Code installato su questo PC, con il tuo abbonamento.

Sicurezza:
  - risponde SOLO a dispositivi di casa (rete locale) o della tua rete Tailscale;
  - serve una password (la trovi nella finestra quando parte);
  - dopo 10 password sbagliate blocca quell'indirizzo per 10 minuti;
  - niente viene salvato, tranne quando dici "salva la foto" o "prendi nota".

Solo libreria standard di Python (3.10+): niente da installare.
"""

from __future__ import annotations

import base64
import hmac
import ipaddress
import json
import re
import secrets
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

CARTELLA = Path(__file__).resolve().parent
CONFIG = CARTELLA / "occhiali_config.json"
FOTO = CARTELLA / "Foto"
NOTE = CARTELLA / "Note.txt"
LAVORO_CLAUDE = CARTELLA / "claude_lavoro"

MAX_BODY = 8 * 1024 * 1024
TAILSCALE = ipaddress.ip_network("100.64.0.0/10")
TAILSCALE_V6 = ipaddress.ip_network("fd7a:115c:a1e0::/48")

PROMPT_SISTEMA = (
    "Sei l'assistente vocale dentro gli occhiali di Davide. "
    "Rispondi sempre in italiano, in 1-3 frasi brevi e naturali, da dire ad alta voce: "
    "niente elenchi, niente markdown, niente emoji, niente link. "
    "Se c'è una foto, è quello che Davide sta guardando in questo momento: "
    "usala per rispondere. Se non sei sicuro di qualcosa, dillo."
)

DEFAULT = {
    "porta": 8191,
    "password": "",
    "lmstudio": "http://127.0.0.1:1234",
    "modello_locale": "",
    "temperatura_max_gpu": 88,
}


# ---------------------------------------------------------------- configurazione


def nuova_password() -> str:
    alfabeto = "abcdefghjkmnpqrstuvwxyz23456789"  # senza lettere che si confondono
    gruppi = ["".join(secrets.choice(alfabeto) for _ in range(4)) for _ in range(3)]
    return "-".join(gruppi)


def carica_config() -> dict:
    cfg = dict(DEFAULT)
    if CONFIG.exists():
        try:
            cfg.update(json.loads(CONFIG.read_text(encoding="utf-8")))
        except (OSError, ValueError):
            print("Attenzione: occhiali_config.json non leggibile, uso i valori di base.")
    if not cfg.get("password"):
        cfg["password"] = nuova_password()
        CONFIG.write_text(json.dumps(cfg, indent=2, ensure_ascii=False), encoding="utf-8")
    return cfg


CFG = carica_config()
LOCK_MODELLO = threading.Lock()  # un modello pesante alla volta
STORIA: list[dict] = []  # ultimi scambi (solo testo), per le domande di seguito
TENTATIVI: dict[str, list[float]] = {}


# ---------------------------------------------------------------- utilità


def indirizzi_locali() -> list[str]:
    ips: set[str] = set()
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ips.add(info[4][0])
    except OSError:
        pass
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("192.168.1.1", 9))  # non manda niente, serve solo a capire l'IP di casa
            ips.add(s.getsockname()[0])
    except OSError:
        pass
    return sorted(ip for ip in ips if not ip.startswith("127."))


def client_ammesso(ip: str) -> bool:
    try:
        addr = ipaddress.ip_address(ip)
    except ValueError:
        return False
    if getattr(addr, "ipv4_mapped", None):
        addr = addr.ipv4_mapped
    return (
        addr.is_loopback
        or addr.is_private
        or addr in TAILSCALE
        or (addr.version == 6 and addr in TAILSCALE_V6)
    )


def bloccato(ip: str) -> bool:
    ora = time.time()
    lista = [t for t in TENTATIVI.get(ip, []) if ora - t < 600]
    TENTATIVI[ip] = lista
    return len(lista) >= 10


def temperatura_gpu() -> int | None:
    exe = shutil.which("nvidia-smi")
    if not exe:
        return None
    try:
        out = subprocess.run(
            [exe, "--query-gpu=temperature.gpu", "--format=csv,noheader,nounits"],
            capture_output=True, text=True, timeout=5,
        ).stdout.strip().splitlines()
        return int(out[0]) if out else None
    except (OSError, ValueError, subprocess.SubprocessError):
        return None


def pulisci(testo: str) -> str:
    testo = re.sub(r"<think>.*?</think>", "", testo, flags=re.S)
    testo = re.sub(r"[*_#`>]+", "", testo)
    return " ".join(testo.split()).strip()


def ricorda(domanda: str, risposta: str) -> None:
    STORIA.extend([{"role": "user", "content": domanda}, {"role": "assistant", "content": risposta}])
    del STORIA[:-8]


# ---------------------------------------------------------------- comandi semplici


def comando(testo: str, foto: bytes | None) -> str | None:
    t = testo.lower().strip()
    if re.match(r"^(salva|scatta)\b", t):
        if not foto:
            return "Non ho una foto da salvare."
        FOTO.mkdir(exist_ok=True)
        nome = FOTO / f"{datetime.now():%Y-%m-%d_%H-%M-%S}.jpg"
        nome.write_bytes(foto)
        return "Foto salvata sul computer."
    m = re.match(r"^\s*(prendi nota|nota|appunta)\b[\s,:]*(.*)", testo, flags=re.I | re.S)
    if m:
        nota = m.group(2).strip()
        if not nota:
            return "Dimmi cosa devo scrivere nella nota."
        with NOTE.open("a", encoding="utf-8") as f:
            f.write(f"{datetime.now():%d/%m/%Y %H:%M}  {nota}\n")
        return "Nota salvata."
    if t in {"dimentica", "ricomincia", "nuova conversazione"}:
        STORIA.clear()
        return "Fatto, ricominciamo da capo."
    return None


# ---------------------------------------------------------------- cervelli


def modello_lmstudio() -> str:
    if CFG.get("modello_locale"):
        return CFG["modello_locale"]
    try:
        with urllib.request.urlopen(f"{CFG['lmstudio']}/api/v0/models", timeout=5) as r:
            dati = json.loads(r.read().decode("utf-8")).get("data", [])
    except (OSError, ValueError):
        raise RuntimeError("LM Studio non risponde. Aprilo e avvia il server.")
    caricati = [m for m in dati if m.get("state") == "loaded"]
    vision = [m for m in caricati if m.get("type") == "vlm"]
    scelto = (vision or caricati or [None])[0]
    if not scelto:
        raise RuntimeError("In LM Studio non c'è nessun modello caricato. Carica Gemma 4.")
    return scelto["id"]


def chiedi_locale(domanda: str, foto: bytes | None) -> str:
    temp = temperatura_gpu()
    if temp is not None and temp >= int(CFG["temperatura_max_gpu"]):
        return f"Il computer è troppo caldo, {temp} gradi. Aspetta un minuto e riprova."
    contenuto: list[dict] | str = domanda
    if foto:
        contenuto = [
            {"type": "text", "text": domanda},
            {"type": "image_url", "image_url": {
                "url": "data:image/jpeg;base64," + base64.b64encode(foto).decode("ascii")}},
        ]
    corpo = {
        "model": modello_lmstudio(),
        "messages": [{"role": "system", "content": PROMPT_SISTEMA}, *STORIA,
                     {"role": "user", "content": contenuto}],
        "max_tokens": 400,
        "temperature": 0.4,
        "stream": False,
    }
    req = urllib.request.Request(
        f"{CFG['lmstudio']}/v1/chat/completions",
        data=json.dumps(corpo).encode("utf-8"),
        headers={"Content-Type": "application/json"},
    )
    try:
        with urllib.request.urlopen(req, timeout=120) as r:
            dati = json.loads(r.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        dettaglio = e.read().decode("utf-8", "replace")[:300]
        raise RuntimeError(f"LM Studio ha dato errore: {dettaglio}")
    except OSError:
        raise RuntimeError("LM Studio non risponde. Aprilo e avvia il server.")
    return pulisci(dati["choices"][0]["message"]["content"])


def chiedi_claude(domanda: str, foto: bytes | None) -> str:
    exe = shutil.which("claude")
    if not exe:
        raise RuntimeError("Claude Code non è installato su questo PC.")
    LAVORO_CLAUDE.mkdir(exist_ok=True)
    file_foto = LAVORO_CLAUDE / "foto.jpg"
    if file_foto.exists():
        file_foto.unlink()
    storia = "\n".join(
        f"{'Davide' if m['role'] == 'user' else 'Tu'}: {m['content']}" for m in STORIA
    )
    prompt = PROMPT_SISTEMA + "\n\n"
    if storia:
        prompt += "Conversazione fino ad ora:\n" + storia + "\n\n"
    if foto:
        file_foto.write_bytes(foto)
        prompt += "La foto di quello che Davide sta guardando è nel file foto.jpg: guardala.\n"
    prompt += "Domanda di Davide: " + domanda
    # La domanda passa da stdin, mai dalla riga di comando: così nessun testo può diventare un comando.
    try:
        r = subprocess.run(
            [exe, "-p", "--output-format", "text", "--allowedTools", "Read",
             "--disallowedTools", "Bash", "Edit", "Write", "NotebookEdit", "WebFetch", "WebSearch"],
            input=prompt, capture_output=True, text=True, encoding="utf-8",
            cwd=LAVORO_CLAUDE, timeout=110,
        )
    except subprocess.TimeoutExpired:
        raise RuntimeError("Claude ci sta mettendo troppo. Riprova.")
    finally:
        if file_foto.exists():
            file_foto.unlink()
    if r.returncode != 0 or not r.stdout.strip():
        raise RuntimeError("Claude non ha risposto: " + (r.stderr or "").strip()[:200])
    return pulisci(r.stdout)


# ---------------------------------------------------------------- server HTTP


class Gestore(BaseHTTPRequestHandler):
    server_version = "OcchialiAI/1.0"

    def log_message(self, fmt, *args):  # niente log con dati personali
        pass

    def _json(self, codice: int, dati: dict) -> None:
        corpo = json.dumps(dati, ensure_ascii=False).encode("utf-8")
        self.send_response(codice)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(corpo)))
        self.end_headers()
        self.wfile.write(corpo)

    def _controlli(self) -> bool:
        ip = self.client_address[0]
        if not client_ammesso(ip):
            self._json(403, {"errore": "Accesso solo da casa o da Tailscale."})
            return False
        if bloccato(ip):
            self._json(429, {"errore": "Troppe password sbagliate. Riprova tra 10 minuti."})
            return False
        auth = self.headers.get("Authorization", "")
        data = auth[7:] if auth.startswith("Bearer ") else ""
        if not hmac.compare_digest(data.encode("utf-8"), CFG["password"].encode("utf-8")):
            TENTATIVI.setdefault(ip, []).append(time.time())
            self._json(401, {"errore": "Password sbagliata."})
            return False
        return True

    def do_GET(self):
        if self.path == "/salute" and client_ammesso(self.client_address[0]):
            self._json(200, {"ok": True})
        else:
            self._json(404, {"errore": "Non trovato."})

    def do_POST(self):
        if self.path != "/chiedi":
            self._json(404, {"errore": "Non trovato."})
            return
        if not self._controlli():
            return
        try:
            lunghezza = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            lunghezza = 0
        if lunghezza <= 0 or lunghezza > MAX_BODY:
            self._json(413, {"errore": "Richiesta troppo grande."})
            return
        try:
            dati = json.loads(self.rfile.read(lunghezza).decode("utf-8"))
            domanda = str(dati.get("testo", "")).strip()[:2000]
            cervello = "claude" if dati.get("cervello") == "claude" else "locale"
            foto = base64.b64decode(dati["immagine"], validate=True) if dati.get("immagine") else None
        except (ValueError, KeyError, TypeError):
            self._json(400, {"errore": "Richiesta non valida."})
            return
        if not domanda:
            self._json(400, {"errore": "Domanda vuota."})
            return

        inizio = time.time()
        risposta = comando(domanda, foto)
        if risposta is None:
            if not LOCK_MODELLO.acquire(timeout=60):
                self._json(503, {"errore": "Sto già rispondendo a un'altra domanda."})
                return
            try:
                risposta = chiedi_claude(domanda, foto) if cervello == "claude" else chiedi_locale(domanda, foto)
                ricorda(domanda, risposta)
            except RuntimeError as e:
                self._json(502, {"errore": str(e)})
                return
            except Exception as e:  # noqa: BLE001 - qualsiasi altro errore torna al telefono
                self._json(500, {"errore": f"Errore imprevisto: {type(e).__name__}"})
                return
            finally:
                LOCK_MODELLO.release()
        secondi = time.time() - inizio
        print(f"[{datetime.now():%H:%M:%S}] {cervello}: risposta in {secondi:.1f} s")
        self._json(200, {"risposta": risposta, "secondi": round(secondi, 1)})


def main() -> None:
    porta = int(CFG["porta"])
    server = ThreadingHTTPServer(("0.0.0.0", porta), Gestore)
    print("=" * 56)
    print("  OCCHIALI AI - server acceso")
    print("=" * 56)
    print("  Scrivi questi dati nell'app sul telefono (ingranaggio):")
    for ip in indirizzi_locali():
        tipo = "Tailscale (fuori casa)" if ipaddress.ip_address(ip) in TAILSCALE else "Wi-Fi di casa"
        print(f"    Indirizzo: {ip}:{porta}    <- {tipo}")
    print(f"    Password:  {CFG['password']}")
    print()
    print("  Cervello locale: carica Gemma 4 in LM Studio e avvia il server.")
    print("  Per spegnere: chiudi questa finestra.")
    print("=" * 56)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    if sys.version_info < (3, 10):
        sys.exit("Serve Python 3.10 o più nuovo.")
    main()
