@echo off
chcp 65001 >nul
title ساخت فایل اجرایی (exe)
echo ============================================
echo  ساخت نسخه‌ی تک‌فایلی ویندوز با PyInstaller
echo ============================================
echo.

where python >nul 2>nul
if %errorlevel% neq 0 (
    echo Python پیدا نشد. از https://www.python.org نصب کن.
    pause
    exit /b 1
)

echo [1/3] نصب PyInstaller...
python -m pip install --upgrade pyinstaller || goto :err

echo [2/3] ساخت exe...
python -m PyInstaller --noconfirm --clean ^
    --name "JungleMan" ^
    --windowed ^
    --add-data "app;app" ^
    --add-data "assets;assets" ^
    --icon app.ico ^
    main.py || goto :err

echo [3/3] ساخت پوشهٔ bin کنار exe...
if not exist "dist\JungleMan\bin" mkdir "dist\JungleMan\bin"
if exist "bin\sing-box.exe" copy /y "bin\sing-box.exe" "dist\JungleMan\bin\sing-box.exe" >nul
if exist "bin\version.txt"  copy /y "bin\version.txt"  "dist\JungleMan\bin\version.txt"  >nul

echo.
echo تمام شد. فایل اجرایی: dist\JungleMan\JungleMan.exe
echo (برای حالت TUN، روی exe راست‌کلیک کن و Run as administrator بزن.)
pause
exit /b 0

:err
echo.
echo ساخت ناموفق بود.
pause
exit /b 1
