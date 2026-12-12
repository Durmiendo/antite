#!/usr/bin/env python3
# Opens an Antite backup (.antite) without the browser and writes everything readable into a folder.
#   pip install cryptography        (version 44 or newer: it has Argon2id)
#   python3 open_antite.py backup.antite out_folder
# The password is asked for; ANTITE_PASSWORD in the environment is taken instead when set.
import base64
import getpass
import hashlib
import io
import json
import os
import re
import sqlite3
import struct
import sys
import zipfile

from cryptography.hazmat.primitives.ciphers.aead import AESGCM, ChaCha20Poly1305

MAGIC = b"ANTITEBK"
AES, XCHACHA, CASCADE = 1, 2, 3
TAG = 16


class NotOpen(Exception):
    pass


def _rotl(v, c):
    return ((v << c) & 0xFFFFFFFF) | (v >> (32 - c))


def _hchacha20(key32, nonce16):
    s = [0x61707865, 0x3320646E, 0x79622D32, 0x6B206574]
    s += list(struct.unpack("<8I", key32)) + list(struct.unpack("<4I", nonce16))

    def qr(a, b, c, d):
        s[a] = (s[a] + s[b]) & 0xFFFFFFFF; s[d] = _rotl(s[d] ^ s[a], 16)
        s[c] = (s[c] + s[d]) & 0xFFFFFFFF; s[b] = _rotl(s[b] ^ s[c], 12)
        s[a] = (s[a] + s[b]) & 0xFFFFFFFF; s[d] = _rotl(s[d] ^ s[a], 8)
        s[c] = (s[c] + s[d]) & 0xFFFFFFFF; s[b] = _rotl(s[b] ^ s[c], 7)

    for _ in range(10):
        qr(0, 4, 8, 12); qr(1, 5, 9, 13); qr(2, 6, 10, 14); qr(3, 7, 11, 15)
        qr(0, 5, 10, 15); qr(1, 6, 11, 12); qr(2, 7, 8, 13); qr(3, 4, 9, 14)
    return struct.pack("<8I", *(s[0:4] + s[12:16]))


def _xchacha_open(key32, nonce24, aad, data):
    sub = _hchacha20(key32, nonce24[:16])
    return ChaCha20Poly1305(sub).decrypt(b"\0\0\0\0" + nonce24[16:24], data, aad)


# A key is 64 bytes: AES-256-GCM takes the first half (and the first 12 bytes of the nonce), XChaCha20-Poly1305 the
# second; the cascade is XChaCha20 inside, AES outside.
def open_with(cipher, key, nonce24, aad, data):
    try:
        if cipher == AES:
            return AESGCM(key[:32]).decrypt(nonce24[:12], data, aad)
        if cipher == XCHACHA:
            return _xchacha_open(key[32:], nonce24, aad, data)
        if cipher == CASCADE:
            inner = AESGCM(key[:32]).decrypt(nonce24[:12], data, aad)
            return _xchacha_open(key[32:], nonce24, aad, inner)
    except Exception as e:
        raise NotOpen(str(e) or type(e).__name__)
    raise NotOpen("unknown cipher %d" % cipher)


# A box: cipher id (1 byte), nonce (24), sealed bytes. Keys and small files are kept this way.
def unbox(key, box, aad=b""):
    if len(box) < 1 + 24 + TAG:
        raise NotOpen("box too short")
    return open_with(box[0], key, box[1:25], aad, box[25:])


def argon2id(password, salt, iterations, memory_kib, lanes):
    from cryptography.hazmat.primitives.kdf.argon2 import Argon2id
    return Argon2id(salt=salt, length=64, iterations=iterations, lanes=lanes, memory_cost=memory_kib).derive(password)


# The outer file: an optional text in the open ending with a zero byte, then the header, then chunks of up to 1 MiB.
def open_backup(raw, password):
    if not raw.startswith(MAGIC):
        end = raw.find(b"\0")
        if end < 0 or not raw[end + 1:].startswith(MAGIC):
            sys.exit("not an Antite backup")
        raw = raw[end + 1:]
    version = raw[8]
    if version == 3:
        size = 43
        cipher = raw[9]
        t, m, p = struct.unpack(">IIB", raw[10:19])
        salt, base = raw[19:35], raw[35:43]
        key = argon2id(password, salt, t, m, p)
    elif version == 2:
        size = 42
        cipher = AES
        t, m, p = struct.unpack(">IIB", raw[9:18])
        salt, base = raw[18:34], raw[34:42]
        key = argon2id(password, salt, t, m, p)
    elif version == 1:
        size = 37
        cipher = AES
        (iterations,) = struct.unpack(">I", raw[9:13])
        salt, base = raw[13:29], raw[29:37]
        key = hashlib.pbkdf2_hmac("sha256", password, salt, iterations, 32) + bytes(32)
    else:
        sys.exit("unsupported backup version %d" % version)
    header = raw[:size]
    out = io.BytesIO()
    pos, index, done = size, 0, False
    while not done:
        if pos + 4 > len(raw):
            raise NotOpen("wrong password or damaged file")
        (n,) = struct.unpack(">I", raw[pos:pos + 4])
        sealed = raw[pos + 4:pos + 4 + n]
        nonce = base + struct.pack(">I", index) + bytes(12)
        try:
            out.write(open_with(cipher, key, nonce, header + b"\0", sealed))
        except NotOpen:
            try:
                out.write(open_with(cipher, key, nonce, header + b"\1", sealed))
            except NotOpen:
                raise NotOpen("wrong password or damaged file")
            done = True
        pos += 4 + n
        index += 1
    return out.getvalue(), key, header, cipher


# An encrypted log: a 256-byte header, then records (length 4, box), each bound to the log, its number and the hash
# of the record before it.
def read_log(data, key):
    if data[:8] != b"ANTLOG01":
        raise NotOpen("not a log")
    log_id = data[9:25]
    pos, n, prev, out = 256, 0, bytes(32), []
    while pos + 4 <= len(data):
        (size,) = struct.unpack(">I", data[pos:pos + 4])
        box = data[pos + 4:pos + 4 + size]
        try:
            out.append(unbox(key, box, log_id + struct.pack(">Q", n) + prev))
        except NotOpen:
            break
        prev = hashlib.sha256(box).digest()
        pos += 4 + size
        n += 1
    return out


def protobuf(b):
    fields, i = {}, 0

    def varint():
        nonlocal i
        v, shift = 0, 0
        while True:
            c = b[i]; i += 1
            v |= (c & 0x7F) << shift
            shift += 7
            if c < 0x80:
                return v

    while i < len(b):
        tag = varint()
        if tag & 7 == 0:
            fields[tag >> 3] = varint()
        elif tag & 7 == 2:
            n = varint()
            fields[tag >> 3] = b[i:i + n].decode("utf-8", "replace"); i += n
        else:
            break
    return fields


# History events in order: 1 visit, 2 title, 3 delete, 5 page as a whole.
def history_of(records):
    pages = {}
    for r in records:
        f = protobuf(r)
        kind, url = f.get(1, 0), f.get(2, "")
        if kind == 1:
            p = pages.setdefault(url, {"url": url, "title": "", "visits": 0, "last": 0})
            p["visits"] += 1
            p["last"] = f.get(4, 0)
            if f.get(3):
                p["title"] = f[3]
        elif kind == 2 and url in pages:
            pages[url]["title"] = f.get(3, "")
        elif kind == 3:
            pages.pop(url, None)
        elif kind == 5:
            pages[url] = {"url": url, "title": f.get(3, ""), "visits": f.get(5, 0), "last": f.get(4, 0)}
    return sorted(pages.values(), key=lambda p: -p["last"])


# A file of the secure storage: a 70-byte header ("AVLT", version 2, cipher), then chunks of 64 KiB, each sealed alone.
def vault_file(data, key):
    if data[:4] != b"AVLT" or data[4] != 2:
        raise NotOpen("not a version 2 vault file")
    cipher = data[5]
    over = 2 * TAG if cipher == CASCADE else TAG
    body = data[70:]
    step = 64 * 1024 + over
    chunks = max(1, (len(body) + step - 1) // step)
    out = io.BytesIO()
    for i in range(chunks):
        part = body[i * step:(i + 1) * step]
        last = i == chunks - 1
        aad = b"AVLT\x01" + struct.pack(">Q", i) + (b"\1" if last else b"\0")
        out.write(open_with(cipher, key, struct.pack(">Q", i) + bytes(16), aad, part))
    return out.getvalue()


def safe(name):
    cleaned = "".join(c if c not in '/\\:*?"<>|\0' else "_" for c in name).strip()
    return "_" if cleaned in ("", ".", "..") else cleaned


def write(path, data):
    os.makedirs(os.path.dirname(path), mode=0o700, exist_ok=True)
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "wb") as f:
        f.write(data if isinstance(data, bytes) else data.encode("utf-8"))


def main():
    if len(sys.argv) != 3:
        sys.exit("usage: open_antite.py backup.antite out_folder")
    src, out = sys.argv[1], sys.argv[2]
    password = os.environ.get("ANTITE_PASSWORD") or getpass.getpass("Backup password: ")
    # A syllable password may be typed in any case and spacing; Antite seals with it lowercase, one space between.
    words = re.findall("[a-z]+", password.lower())
    tries = [password]
    if len(words) in (8, 12, 16, 24) and all(len(w) == 5 for w in words) and " ".join(words) != password:
        tries.append(" ".join(words))
    with open(src, "rb") as f:
        raw = f.read()
    for i, p in enumerate(tries):
        try:
            plain, backup_key, header, _ = open_backup(raw, p.encode("utf-8"))
            break
        except NotOpen as e:
            if i == len(tries) - 1:
                sys.exit(str(e))
    z = zipfile.ZipFile(io.BytesIO(plain))
    manifest = json.loads(z.read("manifest.json"))
    os.umask(0o077)
    os.makedirs(out, mode=0o700)
    files = os.path.abspath(os.path.join(out, "raw"))
    for e in z.infolist():
        target = os.path.abspath(os.path.join(files, e.filename))
        if not target.startswith(files + os.sep):
            continue
        if e.is_dir():
            os.makedirs(target, exist_ok=True)
        else:
            write(target, z.read(e))
    print("files of the backup, as they lie on the phone:", files)

    keys = {}
    for e in z.namelist():
        if e.startswith("keyring/") and not e.endswith("/"):
            box = z.read(e)
            domain = e[len("keyring/"):]
            keys[domain] = box if manifest.get("format") == 1 else unbox(backup_key, box, header + b"keyring")
    data = os.path.join(out, "readable")

    def read(rel):
        p = os.path.join(files, rel)
        return open(p, "rb").read() if os.path.isfile(p) else None

    # Categories: "-" is the tabs outside any category. A locked category's key is locked by the phone or by its own
    # password and is not in the backup; its files stay sealed.
    names = set()
    hist_dir, tabs_dir, key_dir = (os.path.join(files, "files", d) for d in ("history", "tabs", "history/keys"))
    for d, ext in ((hist_dir, ".log"), (tabs_dir, ".tabs")):
        if os.path.isdir(d):
            names |= {f[:-len(ext)] for f in os.listdir(d) if f.endswith(ext)}
    protected_dir = os.path.join(files, "files", "protected-history")
    if os.path.isdir(protected_dir):
        names.update(os.listdir(protected_dir))
    for name in sorted(names):
        box = read("files/history/keys/category-%s.key" % name)
        if box is None or "history" not in keys:
            print("category %s: its key is not in the backup (locked category), skipped" % name)
            continue
        ck = unbox(keys["history"], box, name.encode())
        log = read("files/history/%s.log" % name)
        log_key = ck
        protected = "files/protected-history/%s/" % name
        generation = read(protected + "current")
        if generation is not None:
            prefix = protected + generation.decode("ascii")
            log = read(prefix + ".log")
            log_key = unbox(ck, read(prefix + ".key"), ("history/" + name).encode())
        if log is not None:
            write(os.path.join(data, "history", name + ".json"), json.dumps(history_of(read_log(log, log_key)), ensure_ascii=False, indent=1))
        tabs = read("files/tabs/%s.tabs" % name)
        if tabs is not None:
            write(os.path.join(data, "tabs", name + ".json"), unbox(ck, tabs, ("tabs/" + name).encode()).decode())
        td = os.path.join(tabs_dir, name)
        if os.path.isdir(td):
            for t in os.listdir(td):
                if t.endswith(".thumb"):
                    tid = t[:-6]
                    jpg = unbox(ck, read("files/tabs/%s/%s" % (name, t)), ("thumb/%s/%s" % (name, tid)).encode())
                    write(os.path.join(data, "tabs", name, tid + ".jpg"), jpg)

    db = os.path.join(files, "databases", "vault.db")
    if os.path.isfile(db) and "secrets" in keys:
        con = sqlite3.connect(db)
        con.row_factory = sqlite3.Row
        secrets = {}
        for table, column in (("logins", "password"), ("addresses", "data"), ("cards", "number")):
            rows = []
            for r in con.execute("SELECT * FROM %s" % table):
                row = dict(r)
                b = base64.b64decode(row[column])
                row[column] = "(sealed by the old device key)" if b[:1] == b"\x0c" else unbox(keys["secrets"], b, b"antite-secret").decode()
                rows.append(row)
            secrets[table] = rows
        con.close()
        write(os.path.join(data, "passwords.json"), json.dumps(secrets, ensure_ascii=False, indent=1))

    index = read("files/vault/index.box")
    if index is not None and "vault" in keys:
        plain = unbox(keys["vault"], index, b"antite-vault-index")
        (n,) = struct.unpack(">I", plain[:4])
        meta = json.loads(plain[4:4 + n])
        rest, file_keys = plain[4 + n:], {}
        if meta.get("v", 2) < 3:
            while len(rest) >= 72:
                file_keys[struct.unpack(">q", rest[:8])[0]] = rest[8:72]; rest = rest[72:]
        else:
            while len(rest) >= 10:
                fid, size = struct.unpack(">qH", rest[:10])
                file_keys[fid] = unbox(keys["vault"], rest[10:10 + size], ("antite-vault-file-%d" % fid).encode())
                rest = rest[10 + size:]
        folders = {f["id"]: f for f in meta["folders"]}

        def path_of(fid):
            parts = []
            while fid is not None and fid in folders and len(parts) < 64:
                parts.insert(0, safe(folders[fid]["name"]))
                fid = folders[fid].get("parent")
            return parts

        for item in meta["items"]:
            k = file_keys.get(item["id"])
            enc = read("files/vault/%d.enc" % item["id"])
            if k is None or enc is None:
                continue
            target = os.path.join(data, "vault", *path_of(item.get("folder")), safe(item["name"]))
            if os.path.exists(target):
                target += ".%d" % item["id"]
            write(target, vault_file(enc, k))
    print("decrypted:", data)


if __name__ == "__main__":
    main()
