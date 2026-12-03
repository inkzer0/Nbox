#!/usr/bin/env python3
"""Test the pinned Linux core with both HTTP and SOCKS plus offline SRS seeds."""
import hashlib
import http.server
import json
import os
import pathlib
import socket
import subprocess
import sys
import tempfile
import threading
import time

cli = pathlib.Path(sys.argv[1]).resolve()
root = pathlib.Path(__file__).resolve().parents[1]
assert subprocess.check_output([cli, "version"], text=True).splitlines()[0] == "sing-box version 1.14.7"

with tempfile.TemporaryDirectory() as tmp:
    home = pathlib.Path(tmp)
    seeds = []
    for line in (root / "scripts/rules.sha256").read_text().splitlines():
        digest, filename = line.split()
        asset = root / "app/src/main/assets/rulesets" / filename
        assert hashlib.sha256(asset.read_bytes()).hexdigest() == digest, filename
        subprocess.run([cli, "rule-set", "decompile", asset, "-o", home / (filename + ".json")], check=True)
        seeds.append({"type": "remote", "tag": asset.stem, "format": "binary",
                      "url": f"http://127.0.0.1:1/{filename}", "initial_path": str(asset),
                      "update_interval": "24h"})

    class Echo(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            self.send_response(200)
            self.end_headers()
            self.wfile.write(b"through-official-core")
        def log_message(self, *_):
            pass

    with http.server.ThreadingHTTPServer(("127.0.0.1", 0), Echo) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        with socket.socket() as check:
            check.bind(("127.0.0.1", 0))
            port = check.getsockname()[1]
        config = home / "config.json"
        config.write_text(json.dumps({
            "inbounds": [{"type": "mixed", "listen": "127.0.0.1", "listen_port": port}],
            "outbounds": [{"type": "direct", "tag": "direct"}],
            "experimental": {"cache_file": {"enabled": True}},
            "route": {"rule_set": seeds, "rules": [
                {"rule_set": ["geosite-category-ads-all"], "action": "reject"},
                {"rule_set": ["geoip-cn", "geoip-ir", "geoip-ru"], "action": "route", "outbound": "direct"},
                {"action": "route-options", "override_address": "127.0.0.1", "override_port": server.server_port},
            ], "final": "direct"},
        }))
        cmd = ["-D", home, "-c", config]
        subprocess.run([cli, "check", *cmd], check=True)
        with (home / "core.log").open("w+") as log:
            child = subprocess.Popen([cli, "run", *cmd], stdout=log, stderr=subprocess.STDOUT)
            try:
                deadline = time.monotonic() + 10
                while True:
                    if child.poll() is not None or time.monotonic() > deadline:
                        log.seek(0)
                        raise RuntimeError(log.read())
                    try:
                        with socket.create_connection(("127.0.0.1", port), timeout=0.2):
                            break
                    except OSError:
                        time.sleep(0.05)
                for proxy in ("http", "socks5h"):
                    request = ["curl", "-fsS", "--max-time", "5", "--noproxy", "",
                               "-x", f"{proxy}://127.0.0.1:{port}"]
                    env = {**os.environ, "NO_PROXY": "", "no_proxy": ""}
                    # Route-option override routes both names to the same local endpoint
                    # unless the bundled advertising rule rejected the latter first.
                    result = subprocess.check_output(request + ["http://nbox-control.invalid/"], env=env)
                    assert result == b"through-official-core", (proxy, result)
                    blocked = subprocess.run(request + ["http://doubleclick.net/"], env=env,
                                             stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=False)
                    assert blocked.returncode and b"through-official-core" not in blocked.stdout, proxy
            finally:
                child.terminate()
                child.wait(timeout=8)
                server.shutdown()
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=0.2):
                raise AssertionError("Proxy port still open after stop")
        except ConnectionRefusedError:
            pass
print("Official Linux core: seven offline SRS seeds loaded and an advertising rule matched; HTTP and SOCKS forwarded control traffic; stop closed the listener.")
