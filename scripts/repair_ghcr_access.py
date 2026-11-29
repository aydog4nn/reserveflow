#!/usr/bin/env python3
"""Validate GHCR access, repair the encrypted Vault, and retry the K3s deployment.

Run from WSL: python3 scripts/repair_ghcr_access.py
Secrets are entered privately and never printed or passed as command arguments.
"""

import argparse
import base64
import getpass
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import urllib.error
import urllib.parse
import urllib.request

import yaml
from ansible.parsing.vault import VaultLib, VaultSecret


ROOT = Path(__file__).resolve().parents[1]
DEFAULT_IMAGE = "ghcr.io/aydog4nn/reserveflow-inventory:ci-6-530c21f99063"


class RepairError(Exception):
    """An error message safe to display without exposing credentials."""


class CredentialsError(RepairError):
    """GHCR rejected credentials or package access."""


def request_json(url, headers):
    request = urllib.request.Request(url, headers=headers)
    try:
        with urllib.request.urlopen(request, timeout=20) as response:
            return json.load(response)
    except urllib.error.HTTPError as error:
        error_type = CredentialsError if error.code in (401, 403) else RepairError
        raise error_type(f"GHCR isteği başarısız: HTTP {error.code}.") from None
    except (urllib.error.URLError, TimeoutError):
        raise RepairError("GHCR bağlantısı kurulamadı veya zaman aşımına uğradı.") from None
    except (ValueError, UnicodeError):
        raise RepairError("GHCR beklenen JSON yanıtını vermedi.") from None


def verify_image(username, token, image):
    if not image.startswith("ghcr.io/"):
        raise RepairError("Bu araç yalnızca ghcr.io imajları içindir.")
    image_path = image.removeprefix("ghcr.io/")
    if ":" not in image_path or "@" in image_path:
        raise RepairError("İmajı ghcr.io/sahip/paket:etiket biçiminde belirt.")
    repository, tag = image_path.rsplit(":", 1)
    basic_auth = base64.b64encode(f"{username}:{token}".encode()).decode()
    query = urllib.parse.urlencode({
        "service": "ghcr.io",
        "scope": f"repository:{repository}:pull",
    })
    authorization = request_json(
        f"https://ghcr.io/token?{query}",
        {"Authorization": f"Basic {basic_auth}"},
    )
    if not isinstance(authorization, dict):
        raise RepairError("GHCR beklenen yetkilendirme yanıtını vermedi.")
    bearer = authorization.get("token") or authorization.get("access_token")
    if not bearer:
        raise RepairError("GHCR imaj indirme erişim tokenı döndürmedi.")
    manifest = request_json(
        f"https://ghcr.io/v2/{repository}/manifests/{urllib.parse.quote(tag, safe='')}",
        {
            "Authorization": f"Bearer {bearer}",
            "Accept": ", ".join((
                "application/vnd.oci.image.index.v1+json",
                "application/vnd.docker.distribution.manifest.list.v2+json",
                "application/vnd.oci.image.manifest.v1+json",
                "application/vnd.docker.distribution.manifest.v2+json",
            )),
        },
    )
    if not isinstance(manifest, dict):
        raise RepairError("GHCR beklenen imaj manifestini vermedi.")
    if "manifests" in manifest:
        platforms = [entry.get("platform", {}) for entry in manifest["manifests"]]
        if not any(p.get("os") == "linux" and p.get("architecture") == "amd64"
                   for p in platforms):
            raise RepairError("İmaj listesinde bu sunucu için linux/amd64 sürümü yok.")


def decrypt_values(path, password):
    original = path.read_bytes()
    vault = VaultLib([("default", VaultSecret(password.encode()))])
    try:
        plaintext = vault.decrypt(original)
        values = yaml.safe_load(plaintext)
    except Exception:
        raise RepairError("Kasa açılamadı veya içindeki YAML okunamadı. Dosya değiştirilmedi.") from None
    if not isinstance(values, dict):
        raise RepairError("Kasa içeriği bir YAML değişken listesi olmalı. Dosya değiştirilmedi.")
    return original, values


def save_values(path, original, values, password):
    if path.read_bytes() != original:
        raise RepairError("Kasa işlem sırasında değişmiş. Üzerine yazılmadı.")
    plaintext = yaml.safe_dump(values, allow_unicode=True, sort_keys=False).encode()
    encrypted = VaultLib().encrypt(plaintext, secret=VaultSecret(password.encode()))
    backup = path.with_name(path.name + ".ghcr-backup")
    if not backup.exists():
        with backup.open("xb") as stream:
            stream.write(original)
        backup.chmod(0o600)
    temporary_path = None
    try:
        with tempfile.NamedTemporaryFile(dir=path.parent, prefix=".ghcr-vault-", delete=False) as stream:
            temporary_path = Path(stream.name)
            stream.write(encrypted)
        os.replace(temporary_path, path)
    finally:
        if temporary_path and temporary_path.exists():
            temporary_path.unlink()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--image", default=DEFAULT_IMAGE)
    parser.add_argument("--vault", type=Path, default=ROOT / ".env.ansible-vault")
    parser.add_argument("--inventory", type=Path,
                        default=ROOT / "infra/ansible/inventory.wsl.k3s.local.yaml")
    args = parser.parse_args()
    if sys.platform != "linux":
        raise RepairError("Bu komutu Ubuntu WSL terminalinde çalıştır.")
    if not args.vault.is_file() or not args.inventory.is_file():
        raise RepairError("Vault veya yerel K3s inventory dosyası bulunamadı.")

    password = getpass.getpass("Ansible Vault parolası (görünmez): ")
    original, values = decrypt_values(args.vault, password)
    username = values.get("vault_registry_username", "aydog4nn")
    token = values.get("vault_registry_token", "")
    username = username.strip() if isinstance(username, str) else "aydog4nn"
    token = token.strip() if isinstance(token, str) else ""

    try:
        verify_image(username, token, args.image)
    except CredentialsError as error:
        print(f"Kasadaki registry bilgisi doğrulanamadı: {error}")
        print("Geçerli classic token gerekir: read:packages ve pakete hesap erişimi.")
        username = input(f"GitHub kullanıcı adı [{username}]: ").strip() or username
        token = getpass.getpass("Güncel ham GitHub tokenı (görünmez): ").strip()
        if not token:
            raise RepairError("Token boş. Kasa değiştirilmedi.")
        verify_image(username, token, args.image)

    print("GHCR kimliği ve hedef imaj erişimi doğrulandı.")
    if (values.get("vault_registry_username") != username
            or values.get("vault_registry_token") != token):
        values["vault_registry_username"] = username
        values["vault_registry_token"] = token
        save_values(args.vault, original, values, password)
        print("Kasa şifreli güncellendi; önceki şifreli kopya .env.ansible-vault.ghcr-backup içinde.")
    else:
        print("Kasadaki registry bilgisi zaten geçerli; değiştirilmedi.")

    # The Vault password exists only in a private, temporary Linux directory.
    with tempfile.TemporaryDirectory(prefix="reserveflow-ghcr-") as directory:
        password_file = Path(directory) / "vault-password"
        password_file.write_text(password + "\n", encoding="utf-8")
        password_file.chmod(0o600)
        command = [
            "ansible-playbook", "-i", str(args.inventory),
            str(ROOT / "infra/ansible/kubernetes.yaml"),
            "--vault-password-file", str(password_file),
            "--extra-vars", json.dumps({
                "deployment_vault_file": str(args.vault.resolve()),
                "kubernetes_image_tag": args.image.rsplit(":", 1)[1],
                "inventory_restart": True,
            }),
            "--ask-pass", "--ask-become-pass",
        ]
        print("Ansible dağıtımı başlıyor. SSH/BECOME için K3s VM parolasını gir.", flush=True)
        return subprocess.run(command, cwd=ROOT, check=False).returncode


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (RepairError, FileNotFoundError) as error:
        # Do not print arbitrary exception details: they may contain secret data.
        print(str(error) if isinstance(error, RepairError)
              else "Gerekli dosya veya komut bulunamadı. Ubuntu WSL ve Ansible kurulumunu kontrol et.",
              file=sys.stderr)
        sys.exit(1)
    except (KeyboardInterrupt, EOFError):
        print("\nİşlem iptal edildi.", file=sys.stderr)
        sys.exit(130)
