#!/usr/bin/env python3
"""Exercise generated Android DNS config against a local synthetic server.

This is a Linux loopback fixture; it is not an Android, public resolver, or
mobile-carrier test. The profile and encryption key are test-only.
"""
import array
import http.server
import json
import os
import socket
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

client, server, singbox, config, route = (Path(x).resolve() for x in sys.argv[1:])
protect_path = Path('/tmp/jungle-dns-protect.sock')
protected = []
stop_flag = threading.Event()

class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        body = b'DNS_TUNNEL_OK'
        self.send_response(200)
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)
    def log_message(self, *_):
        pass


def protect_loop(listener):
    listener.settimeout(0.2)
    while not stop_flag.is_set():
        try:
            conn, _ = listener.accept()
        except socket.timeout:
            continue
        except OSError:
            break
        with conn:
            try:
                data, ancillary, _, _ = conn.recvmsg(1, socket.CMSG_SPACE(4 * 4))
                fds = []
                for level, kind, payload in ancillary:
                    if level == socket.SOL_SOCKET and kind == socket.SCM_RIGHTS:
                        numbers = array.array('i')
                        numbers.frombytes(payload[:len(payload) - len(payload) % numbers.itemsize])
                        fds.extend(numbers)
                ok = data == b'\x01' and len(fds) == 1
                for fd in fds:
                    os.close(fd)
                protected.append(ok)
                conn.sendall(b'\x01' if ok else b'\x00')
            except OSError:
                pass


def wait_listen(port, process, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError(f'process exited before listening on port {port}')
        try:
            with socket.create_connection(('127.0.0.1', port), timeout=0.5):
                return
        except OSError:
            time.sleep(0.2)
    raise RuntimeError(f'port {port} did not become ready')


def terminate(process):
    if process is None:
        return
    process.terminate()
    try:
        process.wait(timeout=5)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait()


protect_path.unlink(missing_ok=True)
listener = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
listener.bind(str(protect_path))
listener.listen(100)
threading.Thread(target=protect_loop, args=(listener,), daemon=True).start()
http = http.server.ThreadingHTTPServer(('0.0.0.0', 19280), Handler)
threading.Thread(target=http.serve_forever, daemon=True).start()
with tempfile.TemporaryDirectory() as dirname:
    tmp = Path(dirname)
    (tmp / 'key.txt').write_text('01' * 16)
    (tmp / 'server.toml').write_text('''DOMAIN = ["fixture.example.invalid"]
PROTOCOL_TYPE = "SOCKS5"
UDP_HOST = "127.0.0.1"
UDP_PORT = 19053
DATA_ENCRYPTION_METHOD = 5
ENCRYPTION_KEY_FILE = "key.txt"
''')
    # The standalone test server requires a 32-character fixture key, while
    # an embedded account server can use the 64-character profile key.
    # This only replaces a synthetic key in this temporary fixture.
    client_config = config.read_text()
    assert ('01' * 32) in client_config
    (tmp / 'client.toml').write_text(client_config.replace('01' * 32, '01' * 16))
    # Only the resolver port is changed to avoid requiring a privileged port.
    assert (Path(str(config) + '.resolvers')).read_text() == '127.0.0.1\n'
    (tmp / 'resolvers.txt').write_text('127.0.0.1:19053\n')
    box = json.loads(route.read_text())
    box['inbounds'] = [x for x in box['inbounds'] if x['type'] != 'tun']
    (tmp / 'route.json').write_text(json.dumps(box))
    processes = []
    logs = []
    try:
        def launch(name, args):
            log = (tmp / (name + '.log')).open('w+')
            logs.append((name, log))
            process = subprocess.Popen(args, cwd=tmp, stdin=subprocess.DEVNULL,
                                       stdout=log, stderr=subprocess.STDOUT)
            processes.append(process)
            return process
        relay = launch('server', [str(server), '-config', str(tmp / 'server.toml')])
        time.sleep(1)
        if relay.poll() is not None:
            raise RuntimeError('fixture server exited before client started')
        tunnel = launch('client', [str(client), '-config', str(tmp / 'client.toml'), '-resolvers', str(tmp / 'resolvers.txt')])
        wait_listen(18000, tunnel, 45)
        proxy = launch('sing-box', [str(singbox), 'run', '-c', str(tmp / 'route.json')])
        wait_listen(2080, proxy, 15)
        for scheme in ('--proxy', '--socks5-hostname'):
            result = subprocess.run(['curl', '-fsS', '--max-time', '30', '--noproxy', '', scheme,
                                     '127.0.0.1:2080', 'http://203.0.113.19:19280/'],
                                    check=True, capture_output=True, text=True)
            assert result.stdout == 'DNS_TUNNEL_OK', result.stdout
            print(f'{scheme}: traffic crossed generated sing-box and real MasterDNS tunnel')
        assert any(protected), 'MasterDNS did not request protection of a socket'
        print(f'Fixture protected socket requests: {sum(protected)}')
    except Exception:
        for name, log in logs:
            log.flush()
            log.seek(0)
            print(f'{name} log:\n{log.read()[-1800:]}', file=sys.stderr)
        raise
    finally:
        for process in reversed(processes):
            terminate(process)
        for _, log in logs:
            log.close()
        http.shutdown()
        http.server_close()
        stop_flag.set()
        listener.close()
        protect_path.unlink(missing_ok=True)
