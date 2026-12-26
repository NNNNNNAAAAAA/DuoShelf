"""Loopback-only fixtures. Generates all files and credentials per run, no local user data."""
import base64
import datetime
import hashlib
import http.server
import io
import logging
import socket
import ssl
import stat
import sys
import tempfile
import threading
import time
from pathlib import Path
from urllib.parse import quote, unquote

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
servers = []
tmp = tempfile.TemporaryDirectory(dir=Path(__file__).resolve().parents[1] / ".local")
directory = Path(tmp.name)
content = directory / "data"
(content / root).mkdir(parents=True)
(content / root / leaf).write_bytes(data)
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
        .add_extension(x509.SubjectAlternativeName([x509.DNSName("localhost")]), False)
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

def attr(name, folder):
    item = paramiko.SFTPAttributes()
    item.filename = name
    item.st_mode = stat.S_IFDIR | 0o555 if folder else stat.S_IFREG | 0o444
    item.st_size = 0 if folder else len(data)
    item.st_mtime = item.st_atime = 1700000000
    return item

class ReadOnlySftp(paramiko.SFTPServerInterface):
    def list_folder(self, path):
        if path == "/": return [attr(root, True)]
        if path.rstrip("/") == "/" + root: return [attr(leaf, False)]
        return paramiko.SFTP_NO_SUCH_FILE

    def stat(self, path):
        if path == "/": return attr("", True)
        if path == "/" + root: return attr(root, True)
        if path == "/" + root + "/" + leaf: return attr(leaf, False)
        return paramiko.SFTP_NO_SUCH_FILE

    lstat = stat
    def open(self, path, flags, attr):
        if path != "/" + root + "/" + leaf: return paramiko.SFTP_NO_SUCH_FILE
        handle = paramiko.SFTPHandle()
        handle.readfile = io.BytesIO(data)
        return handle

def handle_ssh(sock):
    transport = paramiko.Transport(sock)
    transport.add_server_key(server_key)
    transport.set_subsystem_handler("sftp", paramiko.SFTPServer, ReadOnlySftp)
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
    class Handler(TLS_FTPHandler if encrypted else FTPHandler):
        pass
    if len(sys.argv) > 1:
        Handler.passive_ports = [int(p) for p in sys.argv[1:]]
    Handler.authorizer = DummyAuthorizer()
    Handler.authorizer.add_user("fixture", secret, str(content), perm="elr")
    if encrypted:
        Handler.certfile = tls
        Handler.tls_control_required = Handler.tls_data_required = True
    s = FTPServer(("127.0.0.1", 0), Handler, ioloop=IOLoop())
    servers.append(s)
    thread(lambda: s.serve_forever(handle_exit=False))
    return s.socket.getsockname()[1]

class Dav(http.server.BaseHTTPRequestHandler):
    def log_message(self, fmt, *args): pass
    def allow(self):
        token = base64.b64encode(("fixture:" + secret).encode()).decode()
        if self.headers.get("Authorization") == "Basic " + token: return True
        self.send_error(401)
        return False

    def do_PROPFIND(self):
        if not self.allow(): return
        path = unquote(self.path).rstrip("/")
        items = [path]
        if self.headers.get("Depth") == "1":
            if path == "": items.append("/" + root)
            elif path == "/" + root: items.append(path + "/" + leaf)
        xml = '<D:multistatus xmlns:D="DAV:">'
        for name in items:
            folder = not name.endswith(leaf)
            href = quote(name) + ("/" if folder else "")
            xml += '<D:response><D:href>' + href + '</D:href><D:propstat><D:prop>'
            xml += '<D:resourcetype>' + ('<D:collection/>' if folder else '') + '</D:resourcetype>'
            xml += '<D:getcontentlength>' + str(len(data)) + '</D:getcontentlength>'
            xml += '<D:getetag>"v1"</D:getetag></D:prop></D:propstat></D:response>'
        encoded = (xml + "</D:multistatus>").encode()
        self.send_response(207)
        self.send_header("Content-Length", str(len(encoded)))
        self.end_headers()
        self.wfile.write(encoded)

    def do_GET(self):
        if not self.allow(): return
        if unquote(self.path) != "/" + root + "/" + leaf:
            self.send_error(404)
            return
        offset = int(self.headers.get("Range", "bytes=0-")[6:-1])
        self.send_response(206 if offset else 200)
        if offset: self.send_header("Content-Range", "bytes %d-%d/%d" % (offset,len(data)-1,len(data)))
        self.send_header("Content-Length", str(len(data) - offset))
        self.end_headers()
        try: self.wfile.write(data[offset:])
        except (BrokenPipeError, OSError): pass

def serve_dav(encrypted):
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Dav)
    if encrypted:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(tls)
        server.socket = ctx.wrap_socket(server.socket, server_side=True)
    thread(server.serve_forever)
    return server.server_port

print(serve_ssh(), serve_ftp(False), serve_ftp(True), serve_dav(False), serve_dav(True),
      hashlib.sha256(data).hexdigest(), certificate, flush=True)
sys.stdin.readline()
for server in servers:
    server.close_all()
for attempt in range(25):
    try:
        tmp.cleanup()
        break
    except PermissionError:
        if attempt == 24:
            raise
        time.sleep(0.1)
