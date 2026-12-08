@echo off
title Occhiali AI - server
cd /d "%~dp0"
set PY=
where py >nul 2>nul && set PY=py -3
if not defined PY where python >nul 2>nul && set PY=python
if not defined PY if exist "%USERPROFILE%\ComfyUI\python_embeded\python.exe" set PY="%USERPROFILE%\ComfyUI\python_embeded\python.exe"
if not defined PY (
  echo Python non trovato. Chiedi a Claude di aiutarti.
  pause
  exit /b 1
)
%PY% -u occhiali_server.py
pause
