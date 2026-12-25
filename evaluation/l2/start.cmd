@echo off
call "%~dp0..\..\l2.cmd" start %*
if errorlevel 1 (
    pause
    exit /b 1
)
