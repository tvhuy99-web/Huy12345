"""Exercise the packaged x86 read-only probe under a real Wine prefix."""
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import tempfile

root = Path(__file__).resolve().parents[1]
exe = root / "app/app/src/main/assets/accessibility/machine-probe.exe"
with tempfile.TemporaryDirectory(prefix="machine-probe-") as prefix:
    env = dict(os.environ, WINEPREFIX=prefix, WINEARCH="win64", WINEDEBUG="-all", WINEDLLOVERRIDES="mscoree,mshtml=")
    try:
        subprocess.run(["wineboot", "-u"], env=env, timeout=90, check=True)
        target = Path(prefix) / "drive_c/winlator-diagnostics"
        target.mkdir()
        shutil.copyfile(exe, target / exe.name)
        salt = secrets.token_hex(16)
        def run():
            nonce = secrets.token_hex(16)
            subprocess.run(["wine", "C:\\winlator-diagnostics\\machine-probe.exe", nonce, salt], env=env, timeout=60, check=True)
            report = (target / (nonce + ".txt")).read_text().splitlines()
            assert report[0] == "WINLATOR-MACHINE-PROBE-1" and report[-1] == "END"
            values = dict(line.split("=", 1) for line in report[1:-1])
            assert len(report) == 9 and set(values) == {"com","wmi","cpu","disk","volume","guid","uuid"}
            assert values["com"] == "ok", values["com"]
            for key, value in values.items():
                assert re.fullmatch(r"ok|ok:[0-9a-f]{64}|empty|unavailable|hash-error|error:[0-9a-f]{8}", value), key
            assert re.fullmatch(r"ok:[0-9a-f]{64}", values["volume"]), values["volume"]
            return values
        first, second = run(), run()
        assert first["volume"] == second["volume"], "Volume changed inside the same prefix"
        print("PASS: Windows probe protocol, actual COM/volume read, repeat stability and no raw identifiers")
    finally:
        subprocess.run(["wineserver","-k"], env=env, timeout=15, check=False)
