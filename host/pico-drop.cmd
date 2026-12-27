@echo off
where py.exe >nul 2>&1
if errorlevel 1 goto python
py -3 -X utf8 "%~dp0pico_drop.py" %*
exit /b %errorlevel%
:python
python -X utf8 "%~dp0pico_drop.py" %*
exit /b %errorlevel%
