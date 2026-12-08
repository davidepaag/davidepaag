# Occhiali AI

Il tuo assistente negli occhiali Ray-Ban Meta, con il cervello sul tuo PC di casa.

```
Occhiali  --Bluetooth-->  Telefono Android  --Wi-Fi / Tailscale-->  PC Windows
(guardano, ascoltano)     (app Occhiali AI)                        (Gemma 4 in LM Studio
                                                                     oppure Claude Code)
```

1. Premi **Chiedi** sull'app e fai la domanda (microfono degli occhiali).
2. L'app scatta una foto dagli occhiali e manda foto + domanda al PC.
3. Il PC risponde e il telefono te la legge negli occhiali, in italiano.

## Cartelle

- `app-android/` — l'app per il telefono. Parte dall'app d'esempio ufficiale di Meta
  (CameraAccess, toolkit 1.1.0) con in più il pannello "Occhiali AI".
  La compila GitHub da solo (azione "Occhiali AI - crea l'app Android").
- `server-pc/` — il server per il PC: `Avvia Occhiali AI.bat`. Solo Python, niente da installare.

## Cosa sai dire

- Qualsiasi domanda su quello che guardi: "cosa sto guardando?", "leggimi e traducimi questo".
- "**Salva la foto**": la salva sul PC in `server-pc/Foto`.
- "**Prendi nota** comprare il latte": la scrive in `server-pc/Note.txt`.
- "**Ricomincia**": dimentica la conversazione.

## Sicurezza

- Il server risponde solo a dispositivi di casa o della tua rete Tailscale, e con password.
- Dopo 10 password sbagliate blocca quell'indirizzo per 10 minuti.
- Con "AI locale" niente esce dal PC. Con "Claude" la foto e la domanda vanno a Claude online.
- Le statistiche verso Meta sono disattivate nell'app.
- Se la scheda video supera 88 °C, il cervello locale aspetta.
