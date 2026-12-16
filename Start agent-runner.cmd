@echo off
rem Double-click to start agent-runner; deploy\desktop\desktop.py does the work.
setlocal
set "LAUNCHER=%~dp0deploy\desktop\desktop.py"
where py >nul 2>nul
if not errorlevel 1 goto use_py
where python >nul 2>nul
if not errorlevel 1 goto use_python
echo Python 3.12 or later is needed. Install it from https://www.python.org/downloads/ and tick "Add python.exe to PATH", then double-click this file again.
pause
exit /b 1
:use_py
py -3 "%LAUNCHER%" start
goto done
:use_python
python "%LAUNCHER%" start
:done
if errorlevel 1 (
  echo.
  pause
  exit /b 1
)
timeout /t 5 >nul
