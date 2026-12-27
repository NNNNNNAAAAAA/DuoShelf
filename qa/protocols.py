"""Loopback-only fixtures. Generates all files and credentials per run, no local user data."""
import base64
import datetime
import hashlib
import http.server
import ipaddress
import os
import logging
import socket
import ssl
import sys
import tempfile
import threading
import time
from pathlib import Path
from urllib.parse import quote, unquote, urlsplit

import paramiko
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import NameOID
from pyftpdlib.authorizers import DummyAuthorizer
from pyftpdlib.handlers import FTPHandler, TLS_FTPHandler
from pyftpdlib.ioloop import IOLoop
from pyftpdlib.servers import FTPServer

logging.disable(logging.CRITICAL)
secret = sys.stdin.readline().strip()
assert len(secret) >= 16
root = "样本"
leaf = "read + 01.bin"
data = bytes(range(251)) * 9667 + b"duoshelf-tail"
stop_ftp = threading.Event()
ftp_threads = []
tmp = tempfile.TemporaryDirectory(dir=Path(__file__).resolve().parents[1] / ".local")
directory = Path(tmp.name)
def samples(kind):
    dest = directory / kind
    (dest / root).mkdir(parents=True)
    (dest / root / leaf).write_bytes(data)
    return dest

content = samples("sftp")
server_key = paramiko.RSAKey.generate(2048)

def thread(fn):
    threading.Thread(target=fn, daemon=True).start()

def cert():
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "localhost")])
    now = datetime.datetime.now(datetime.timezone.utc)
    certificate = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
        .public_key(key.public_key()).serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(minutes=1))
        .not_valid_after(now + datetime.timedelta(hours=1))
        .add_extension(x509.SubjectAlternativeName([x509.DNSName("localhost"), x509.IPAddress(ipaddress.ip_address("10.0.2.2"))]), False)
        .sign(key, hashes.SHA256()))
    path = directory / "loopback.pem"
    path.write_bytes(certificate.public_bytes(serialization.Encoding.PEM) +
        key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
    return str(path), base64.b64encode(certificate.public_bytes(serialization.Encoding.DER)).decode()

tls, certificate = cert()

class Ssh(paramiko.ServerInterface):
    def check_auth_password(self, username, password):
        if username == "fixture" and password == secret:
            return paramiko.AUTH_SUCCESSFUL
        return paramiko.AUTH_FAILED

    def get_allowed_auths(self, username):
        return "password"

    def check_channel_request(self, kind, chanid):
        return paramiko.OPEN_SUCCEEDED if kind == "session" else paramiko.OPEN_FAILED_ADMINISTRATIVELY_PROHIBITED

def fixture_path(path, base=content):
    if not path.startswith("/") or "\\" in path or ":" in path:
        raise PermissionError("Invalid fixture path")
    target = (base / path.lstrip("/")).resolve()
    if not target.is_relative_to(base) or target.is_reserved():
        raise PermissionError("Outside test root")
    return target

def sftp_result(fn):
    def call(self, *args):
        try:
            return fn(self, *args)
        except OSError as err:
            return paramiko.SFTPServer.convert_errno(err.errno or 13)
    return call

class ScratchSftp(paramiko.SFTPServerInterface):
    @sftp_result
    def list_folder(self, path):
        return [paramiko.SFTPAttributes.from_stat(f.stat(), f.name) for f in fixture_path(path).iterdir()]

    @sftp_result
    def stat(self, path):
        f = fixture_path(path)
        return paramiko.SFTPAttributes.from_stat(f.stat(), f.name)

    lstat = stat

    @sftp_result
    def open(self, path, flags, attr):
        handle = paramiko.SFTPHandle(flags)
        f = fixture_path(path)
        if flags & (os.O_WRONLY | os.O_RDWR):
            handle.writefile = f.open("xb")
        else:
            handle.readfile = f.open("rb")
        return handle

    @sftp_result
    def mkdir(self, path, attr):
        fixture_path(path).mkdir()
        return paramiko.SFTP_OK

    @sftp_result
    def rename(self, old, new):
        dst = fixture_path(new)
        if dst.exists():
            return paramiko.SFTP_FAILURE
        fixture_path(old).rename(dst)
        return paramiko.SFTP_OK

    @sftp_result
    def remove(self, path):
        fixture_path(path).unlink()
        return paramiko.SFTP_OK

    @sftp_result
    def rmdir(self, path):
        fixture_path(path).rmdir()
        return paramiko.SFTP_OK

def handle_ssh(sock):
    transport = paramiko.Transport(sock)
    transport.add_server_key(server_key)
    transport.set_subsystem_handler("sftp", paramiko.SFTPServer, ScratchSftp)
    try:
        transport.start_server(server=Ssh())
        channel = transport.accept(15)
        while channel and transport.is_active():
            time.sleep(.2)
    except Exception:
        pass
    finally:
        transport.close()

def serve_ssh():
    listener = socket.create_server(("127.0.0.1", 0))
    def accept():
        while True:
            sock, _ = listener.accept()
            thread(lambda sock=sock: handle_ssh(sock))
    thread(accept)
    return listener.getsockname()[1]

def serve_ftp(encrypted):
    base = samples("ftps" if encrypted else "ftp")
    short = base / root / "short-once.bin"
    short.write_bytes(data[:64123])
    interrupted = False

    class Handler(TLS_FTPHandler if encrypted else FTPHandler):
        def ftp_RETR(self, file):
            nonlocal interrupted
            if Path(file) == short:
                if not interrupted:
                    interrupted = True
                    # Advertise the real size but end the first data connection early.
                    self.push_dtp_data(data[:16007], cmd="RETR")
                    return file
                (base / root / "reopened.txt").touch()
            return super().ftp_RETR(file)

    if sys.argv[1:] == ["--emulator"]:
        # Keep individual writes small on the emulator's NAT path. This is a
        # correctness fixture, not a throughput test. ADB and host runs are unpaced.
        class Paced(Handler.dtp_handler):
            ac_out_buffer_size = 8192
            def send(self, data):
                time.sleep(0.001)
                return super().send(data)
        Handler.dtp_handler = Paced
    elif len(sys.argv) > 1:
        Handler.passive_ports = [int(p) for p in sys.argv[1:]]
    Handler.authorizer = DummyAuthorizer()
    Handler.authorizer.add_user("fixture", secret, str(base), perm="elradfmw")
    if encrypted:
        Handler.certfile = tls
        Handler.tls_control_required = Handler.tls_data_required = True
    s = FTPServer(("127.0.0.1", 0), Handler, ioloop=IOLoop())
    # Only the polling thread may close its sockets. Closing the selector
    # concurrently with select() can raise during fixture shutdown on Windows.
    def run():
        try:
            while not stop_ftp.is_set():
                s.serve_forever(timeout=0.1, blocking=False, handle_exit=False)
        finally:
            s.close_all()

    worker = threading.Thread(target=run, daemon=True)
    ftp_threads.append(worker)
    worker.start()
    return s.socket.getsockname()[1]

class Dav(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, fmt, *args): pass
    def handle_one_request(self):
        try: super().handle_one_request()
        except (ConnectionResetError, BrokenPipeError): self.close_connection = True
    def allow(self):
        token = base64.b64encode(("fixture:" + secret).encode()).decode()
        if self.headers.get("Authorization") == "Basic " + token: return True
        self.send_error(401)
        return False

    def target(self):
        return fixture_path(unquote(urlsplit(self.path).path), self.server.share)

    def status(self, code):
        self.send_response(code)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def tag(self, path):
        digest = hashlib.sha256()
        with path.open("rb") as source:
            for chunk in iter(lambda: source.read(128 * 1024), b""):
                digest.update(chunk)
        return '"' + digest.hexdigest() + '"'

    def do_PROPFIND(self):
        if not self.allow(): return
        self.rfile.read(int(self.headers.get('Content-Length', '0')))
        path = self.target()
        if not path.exists(): return self.send_error(404)
        items = [path]
        if self.headers.get("Depth") == "1" and path.is_dir():
            items += list(path.iterdir())
        xml = '<D:multistatus xmlns:D="DAV:">'
        for item in items:
            folder = item.is_dir()
            href = "/" if item == self.server.share else "/" + quote(item.relative_to(self.server.share).as_posix()) + ("/" if folder else "")
            xml += '<D:response><D:href>' + href + '</D:href><D:propstat><D:prop>'
            xml += '<D:resourcetype>' + ('<D:collection/>' if folder else '') + '</D:resourcetype>'
            if not folder:
                xml += '<D:getcontentlength>' + str(item.stat().st_size) + '</D:getcontentlength>'
                xml += '<D:getetag>' + self.tag(item) + '</D:getetag>'
            xml += '</D:prop></D:propstat></D:response>'
        encoded = (xml + "</D:multistatus>").encode()
        self.send_response(207)
        self.send_header("Content-Length", str(len(encoded)))
        self.end_headers()
        self.wfile.write(encoded)

    def do_GET(self):
        if not self.allow(): return
        path = self.target()
        if not path.is_file(): return self.send_error(404)
        expected = self.headers.get("If-Match")
        if expected is not None and expected != self.tag(path): return self.send_error(412)
        offset = int(self.headers.get("Range", "bytes=0-")[6:-1])
        with path.open("rb") as source:
            length = os.fstat(source.fileno()).st_size
            if offset < 0 or offset > length: return self.send_error(416)
            self.send_response(206 if offset else 200)
            if offset: self.send_header("Content-Range", "bytes %d-%d/%d" % (offset, length - 1, length))
            self.send_header("Content-Length", str(length - offset))
            self.end_headers()
            source.seek(offset)
            for chunk in iter(lambda: source.read(128 * 1024), b""):
                self.wfile.write(chunk)

    def do_PUT(self):
        if not self.allow(): return
        path = self.target()
        if path.exists() or self.headers.get("If-None-Match") != "*": return self.send_error(412)
        size = int(self.headers.get("Content-Length", "-1"))
        if size < 0 or size > 32*1024*1024: return self.send_error(413)
        # The relay fixture receives a full SMB sample. Bound memory on both
        # sides and send the success response only after the entire write.
        sink = path.open("xb")
        complete = False
        try:
            with sink:
                remaining = size
                while remaining:
                    chunk = self.rfile.read(min(remaining, 128 * 1024))
                    if not chunk: return self.send_error(400)
                    sink.write(chunk)
                    remaining -= len(chunk)
            complete = True
        finally:
            if not complete: path.unlink(missing_ok=True)
        self.status(201)

    def do_MKCOL(self):
        if not self.allow(): return
        path = self.target()
        if path.exists(): return self.send_error(405)
        path.mkdir()
        self.status(201)

    def do_MOVE(self):
        if not self.allow(): return
        dest = urlsplit(self.headers["Destination"])
        if dest.netloc != self.headers["Host"]: return self.send_error(403)
        target = fixture_path(unquote(dest.path), self.server.share)
        if self.headers.get("Overwrite") != "F" or target.exists(): return self.send_error(412)
        self.target().rename(target)
        self.status(201)

    def do_DELETE(self):
        if not self.allow(): return
        path = self.target()
        if path.is_dir(): return self.send_error(403)
        if self.headers.get("If-Match") != self.tag(path): return self.send_error(412)
        path.unlink()
        self.status(204)

def serve_dav(encrypted):
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Dav)
    server.share = samples("davs" if encrypted else "dav")
    if encrypted:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(tls)
        server.socket = ctx.wrap_socket(server.socket, server_side=True)
    thread(server.serve_forever)
    return server.server_port

print(serve_ssh(), serve_ftp(False), serve_ftp(True), serve_dav(False), serve_dav(True),
      hashlib.sha256(data).hexdigest(), certificate, flush=True)
sys.stdin.readline()
stop_ftp.set()
for worker in ftp_threads:
    worker.join()
for attempt in range(25):
    try:
        tmp.cleanup()
        break
    except PermissionError:
        if attempt == 24:
            raise
        time.sleep(0.1)
