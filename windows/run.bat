@echo off
chcp 65001 >nul
title VPN شخصی من

REM --- auto-elevate to admin (needed for TUN mode) ---
net session >nul 2>&1
if %errorlevel% neq 0 (
    echo در حال درخواست دسترسی ادمین...
    powershell -Command "Start-Process '%~f0' -Verb RunAs"
    exit /b
)

where python >nul 2>nul
if %errorlevel% neq 0 (
    echo Python پیدا نشد!
    echo از https://www.python.org دانلود و نصب کن و حتما تیک "Add python.exe to PATH" را بزن.
    pause
    exit /b 1
)

python main.py
pause
