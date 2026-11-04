#!/usr/bin/env python3
"""Выдача кодов активации eurus cr. Работает офлайн, сервер не нужен.

  python scripts/issue_code.py init          # один раз: создаёт ключ и кладёт открытый ключ в приложение
  python scripts/issue_code.py A1B2-C3D4-E5F6   # ID с экрана приложения -> код активации
"""
import base64, os, pathlib, sys
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

KEY = pathlib.Path.home() / ".eurus_license_key.pem"
PUB = pathlib.Path(__file__).resolve().parent.parent / "app/src/main/assets/pubkey.txt"


def init():
    if KEY.exists():
        sys.exit(f"Ключ уже существует: {KEY}\nУдалять его нельзя: без него нельзя выдавать коды для текущей сборки.")
    k = ec.generate_private_key(ec.SECP256R1())
    KEY.write_bytes(k.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                    serialization.NoEncryption()))
    os.chmod(KEY, 0o600)
    der = k.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
    PUB.write_text(base64.b64encode(der).decode() + "\n")
    print(f"Готово.\nПриватный ключ: {KEY}  (сохрани копию в надёжном месте, никому не показывай)")
    print(f"Открытый ключ записан в: {PUB}\nТеперь закоммить и запушь, дождись сборки APK и раздавай уже её.")


def issue(did):
    did = did.upper().replace("-", "").replace(" ", "")
    if len(did) != 12 or any(c not in "0123456789ABCDEF" for c in did):
        sys.exit("ID должен выглядеть так: A1B2-C3D4-E5F6")
    if not KEY.exists():
        sys.exit("Сначала выполни: python scripts/issue_code.py init")
    k = serialization.load_pem_private_key(KEY.read_bytes(), None)
    print(base64.urlsafe_b64encode(k.sign(did.encode(), ec.ECDSA(hashes.SHA256()))).decode())


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    init() if sys.argv[1] == "init" else issue(sys.argv[1])
