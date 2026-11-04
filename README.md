# eurus cr (Android APK)
Push в main -> GitHub Actions собирает app-debug.apk и кладёт его в Releases.

## Активация (офлайн, сервер не нужен)
1. Один раз в Termux: `pkg install python-cryptography`, затем `python scripts/issue_code.py init`.
   Закоммить и запушь `app/src/main/assets/pubkey.txt`, дождись сборки и раздавай именно эту сборку.
2. Человек ставит APK, видит ID вида A1B2-C3D4-E5F6 и присылает его тебе.
3. `python scripts/issue_code.py A1B2-C3D4-E5F6` -> печатает код. Отправь его человеку, он вставляет код в приложении.
Код подходит только к тому телефону, чей ID был подписан. Приватный ключ: ~/.eurus_license_key.pem (храни копию).
