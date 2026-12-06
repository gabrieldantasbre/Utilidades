import json
import os
import secrets
import shutil
import sys
from pathlib import Path

from PySide6.QtCore import QByteArray, QObject, QProcess, QProcessEnvironment, QUrl, Signal
from PySide6.QtNetwork import QNetworkAccessManager, QNetworkReply, QNetworkRequest


class LocalBackend(QObject):
    ready = Signal()
    unavailable = Signal(str)

    def __init__(self, database, parent=None):
        super().__init__(parent)
        self.database = database
        self.token = secrets.token_urlsafe(32)
        self.port = None
        self.closing = False
        self.pending_output = b""
        self.process = QProcess(self)
        self.process.setProcessChannelMode(QProcess.ProcessChannelMode.MergedChannels)
        self.process.readyReadStandardOutput.connect(self._read_output)
        self.process.errorOccurred.connect(self._process_error)
        self.process.finished.connect(self._process_finished)
        self.network = QNetworkAccessManager(self)
        self.network.setTransferTimeout(15_000)

    def start(self):
        if getattr(sys, "frozen", False):
            bundle = Path(sys.executable).parent
            java = bundle / "java" / "bin" / "java.exe"
            jar = bundle / "planner-backend.jar"
        else:
            java_home = os.environ.get("JAVA_HOME")
            java = Path(java_home) / "bin" / "java.exe" if java_home else shutil.which("java")
            jar = Path(__file__).resolve().parents[1] / "backend" / "target" / "planner-backend.jar"
        if not java or not Path(java).is_file() or not jar.is_file():
            self.unavailable.emit("O Java ou o arquivo planner-backend.jar não está na pasta esperada.")
            return

        environment = QProcessEnvironment.systemEnvironment()
        environment.insert("PLANNER_TOKEN", self.token)
        environment.insert("PLANNER_DB", str(self.database))
        self.process.setProcessEnvironment(environment)
        self.process.setWorkingDirectory(str(jar.parent))
        self.process.start(str(java), [
            "--enable-native-access=ALL-UNNAMED", "-jar", str(jar),
            "--spring.config.location=classpath:/application.properties",
            "--debug=false", "--trace=false", "--server.address=127.0.0.1", "--server.port=0",
            "--logging.level.root=WARN",
        ])

    def stop(self):
        self.closing = True
        if self.process.state() != QProcess.ProcessState.NotRunning:
            self.process.closeWriteChannel()
            if not self.process.waitForFinished(2500):
                self.process.kill()
                self.process.waitForFinished(1500)

    def request(self, method, endpoint, payload, callback):
        if self.port is None:
            callback(None, "O serviço local ainda não está disponível.")
            return
        request = QNetworkRequest(QUrl(f"http://127.0.0.1:{self.port}/api/{endpoint}"))
        request.setRawHeader(b"X-Planner-Token", self.token.encode("ascii"))
        if method == "GET":
            reply = self.network.get(request)
        else:
            request.setHeader(QNetworkRequest.KnownHeaders.ContentTypeHeader, "application/json")
            content = QByteArray(json.dumps(payload, ensure_ascii=False).encode("utf-8"))
            reply = self.network.sendCustomRequest(request, method.encode("ascii"), content)

        def completed():
            raw = bytes(reply.readAll())
            try:
                data = json.loads(raw) if raw else {}
            except (ValueError, UnicodeError):
                data = {}
            error = None
            if reply.error() != QNetworkReply.NetworkError.NoError:
                message = data.get("message") if isinstance(data, dict) else None
                error = message or "Falha ao acessar o serviço local do Planner."
            reply.deleteLater()
            callback(data, error)

        reply.finished.connect(completed)

    def _read_output(self):
        self.pending_output += bytes(self.process.readAllStandardOutput())
        lines = self.pending_output.split(b"\n")
        self.pending_output = lines.pop()
        for raw in lines:
            line = raw.decode("utf-8", errors="replace").strip()
            if line.startswith("PLANNER_PORT=") and self.port is None and not self.closing:
                self.port = int(line.removeprefix("PLANNER_PORT="))
                self.ready.emit()
            elif line and sys.stderr is not None:
                print(line, file=sys.stderr)

    def _process_error(self, error):
        if error == QProcess.ProcessError.FailedToStart and not self.closing:
            self.unavailable.emit("Não foi possível iniciar o Java. " + self.process.errorString())

    def _process_finished(self, exit_code, _status):
        self.port = None
        if not self.closing:
            self.unavailable.emit(f"O serviço local foi encerrado (código {exit_code}).")
