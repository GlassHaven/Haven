---
layout: default
title: Backup file format
---

# Backup file format and remote sync

Under **Settings -> Backup**, Haven exports your saved setup into a single password-encrypted `.enc` file and can optionally sync that encrypted file to any SFTP, SMB, or rclone cloud connection.

This page covers what backups include (and exclude), how remote sync works, the binary wire format, and a standalone Python script to decrypt a backup on a computer if you ever lose your phone.

## What is included and excluded

An encrypted `.enc` backup includes:

- Saved connections, connection groups, identities, and workspaces
- Software SSH private keys, `step-ca` configurations, pinned `known_hosts`, and pinned TLS certificates
- Authenticator (TOTP) secrets and `age` X25519 encryption identities
- Port-forward rules, standalone tunnel configurations (WireGuard, Tailscale, OpenVPN, AnyConnect, NetBird, Yggdrasil, `stunnel`), rclone remotes, folder-sync profiles, and Mail Rules
- Saved AI chat transcripts and per-profile Personal Memory Vault entries
- App preferences (including custom terminal keyboard toolbars and custom 16-color terminal schemes)

Backups **cannot or do not include**:

- **Hardware-backed SSH keys** minted inside Android Keystore / StrongBox (`Security-chip keys`) or resident on external FIDO2 security keys. Their private keys cannot leave the hardware chip; Haven tells you during export if any hardware-backed keys were skipped.
- **Local Linux containers and VM disk images** (PRoot distro rootfses, UML ext4 images, and QEMU `.qcow2` disks), which can be gigabytes in size. Back up important files from inside your containers separately before uninstalling Haven.

## Remote backup sync

Under **Settings -> Backup -> Sync to a remote**, you can bind backups to any saved SFTP, SMB, or rclone cloud connection and remote file path:

- **Manual Push / Pull:** Connect the target storage profile in the **Files** tab (or let Haven connect stored credentials), then tap **Push** or **Pull** under **Settings -> Backup**.
- **Automatic Push and Pull:** Enable **Push automatically** to upload a fresh encrypted snapshot whenever your saved profiles or keys change, or **Pull automatically** on a schedule (15 minutes, 1 hour, 6 hours, or 24 hours).
- **Overwrite safety:** Before pushing a new file, Haven rotates the previous remote file to `.prev` and refuses to overwrite a remote backup whose creation timestamp is newer than a recently restored local file.

## Wire format

Every Haven backup file is a single binary envelope:

```
+-----------------+-----------------+-----------------+-------------------+
| MAGIC (15)      | salt (16)       | iv (12)         | AES-GCM ciphertext|
| HAVEN_BACKUP_V2 | random          | random          | (+ 16-byte GCM tag|
|                 |                 |                 |  at end of stream)|
+-----------------+-----------------+-----------------+-------------------+
```

| Field | Size (bytes) | Description |
| --- | --- | --- |
| `MAGIC` | 15 | ASCII magic header and KDF selector: `HAVEN_BACKUP_V2` (600,000 PBKDF2 iterations, current) or `HAVEN_BACKUP_V1` (100,000 iterations, legacy files still accepted on restore). |
| `salt` | 16 | Random per-export salt for PBKDF2. |
| `iv` | 12 | Random per-export nonce for AES-GCM. |
| `ciphertext` | remaining | AES-256-GCM ciphertext over the UTF-8 JSON payload, followed by the 16-byte GCM authentication tag. |

- **Key derivation:** PBKDF2-HMAC-SHA256 producing a 256-bit AES key from the UTF-8 password and `salt`, using **600,000** iterations for `HAVEN_BACKUP_V2` (or **100,000** for older `HAVEN_BACKUP_V1` exports).
- **Encryption:** AES-256-GCM with a 128-bit authentication tag and no associated data (`AAD = None`). Modifying any byte of `salt`, `iv`, or `ciphertext` causes tag verification to fail on decrypt.

### JSON payload structure

Decrypting the ciphertext yields a single UTF-8 JSON object. Aside from `version`, top-level keys are optional so older backups restore cleanly into newer releases:

```json
{
  "version": 2,
  "created": 1767225600000,
  "connections":       [ { "id": "...", "label": "..." } ],
  "groups":            [ ... ],
  "identities":        [ ... ],
  "stepCaConfigs":     [ ... ],
  "keys":              [ { "id": "...", "privateKeyBytes": "<base64>" } ],
  "totp":              [ { "id": "...", "secret": "<base32>" } ],
  "ageIdentities":     [ { "id": "...", "recipient": "age1...", "secret": "AGE-SECRET-KEY-1..." } ],
  "knownHosts":        [ ... ],
  "knownTlsCerts":     [ ... ],
  "portForwards":      [ ... ],
  "tunnels":           [ { "configText": "<base64>" } ],
  "workspaces":        [ { "id": "...", "items": [ ... ] } ],
  "syncProfiles":      [ ... ],
  "mailRules":         [ ... ],
  "chatConversations": [ { "id": "...", "messages": [ ... ] } ],
  "chatMemories":      [ { "id": "...", "profileId": "...", "memoryKey": "..." } ],
  "settings":          { ... }
}
```

Inside the encrypted envelope, exported secrets (software SSH keys, saved passwords, tunnel configs, TOTP seeds, `age` keys, and saved chat memories) are stored in plaintext/base64 form rather than wrapped in the source phone's Android Keystore, because a replacement phone does not possess the old phone's hardware Keystore key.

## Manual decryption on a computer (Python)

If you lose your phone and need to extract an SSH key, TOTP seed, or server address without installing Haven, use Python 3.8+ with `pip install cryptography`:

```python
#!/usr/bin/env python3
"""Decrypt a Haven backup (.enc) file to JSON on stdout.

Usage: python3 decrypt-haven-backup.py <file.enc> <password>
"""
import sys
from cryptography.hazmat.primitives.kdf.pbkdf2 import PBKDF2HMAC
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

ITERATIONS_BY_MAGIC = {
    b"HAVEN_BACKUP_V2": 600_000,
    b"HAVEN_BACKUP_V1": 100_000,
}
MAGIC_LEN = 15
SALT_LEN = 16
IV_LEN = 12


def decrypt_haven_backup(data: bytes, password: str) -> bytes:
    magic = data[:MAGIC_LEN]
    iterations = ITERATIONS_BY_MAGIC.get(magic)
    if iterations is None:
        raise ValueError("Not a Haven backup file (unrecognized 15-byte magic header)")
    if len(data) < MAGIC_LEN + SALT_LEN + IV_LEN + 16:
        raise ValueError(f"File too short ({len(data)} bytes); likely truncated during transfer")
    salt = data[MAGIC_LEN : MAGIC_LEN + SALT_LEN]
    iv = data[MAGIC_LEN + SALT_LEN : MAGIC_LEN + SALT_LEN + IV_LEN]
    ciphertext = data[MAGIC_LEN + SALT_LEN + IV_LEN :]
    kdf = PBKDF2HMAC(
        algorithm=hashes.SHA256(),
        length=32,
        salt=salt,
        iterations=iterations,
    )
    key = kdf.derive(password.encode("utf-8"))
    return AESGCM(key).decrypt(iv, ciphertext, associated_data=None)


if __name__ == "__main__":
    if len(sys.argv) != 3:
        print(__doc__, file=sys.stderr)
        sys.exit(2)
    with open(sys.argv[1], "rb") as f:
        raw = f.read()
    try:
        plaintext = decrypt_haven_backup(raw, sys.argv[2])
    except Exception as e:
        print(f"decrypt failed: {type(e).__name__}: {e}", file=sys.stderr)
        sys.exit(1)
    sys.stdout.buffer.write(plaintext)
```

Example usage:

```bash
python3 decrypt-haven-backup.py haven-backup.enc 'your-passphrase' > backup.json
jq '.connections | length' backup.json
```

Delete `backup.json` securely when finished, since it holds unencrypted SSH keys and credentials.

## Troubleshooting failed imports

| Error | Cause and fix |
| --- | --- |
| `Not a Haven backup file` | The first 15 bytes are neither `HAVEN_BACKUP_V2` nor `HAVEN_BACKUP_V1`. Check that you selected the `.enc` backup file rather than an unrelated file. |
| `File too short` | The file is under 59 bytes and was truncated during download or copy. Re-export or re-transfer the file. |
| `InvalidTag` / decryption failed | Either the password does not match or a sync/messaging app altered bytes in transit. Compare `sha256sum` of the `.enc` file on both devices. |

## Security guidance

- Use a random password or multi-word passphrase (at least 12–16 characters). While `HAVEN_BACKUP_V2` runs 600,000 PBKDF2-HMAC-SHA256 iterations, an offline attacker who obtains a copy of your `.enc` file can still test weak passwords at scale on GPUs.
- Treat decrypted JSON output with the same care as `~/.ssh/` and a password-manager export.

---

[← All features](FEATURES.md) · [Security & privacy](features/security.md)
