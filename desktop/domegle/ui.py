"""PySide6 shell around the WebRTC page."""

from __future__ import annotations

import logging

from PySide6.QtCore import QUrl, Qt
from PySide6.QtGui import QDesktopServices, QIcon
from PySide6.QtWebEngineCore import QWebEnginePage, QWebEnginePermission, QWebEngineSettings
from PySide6.QtWebEngineWidgets import QWebEngineView
from PySide6.QtWidgets import QMainWindow
from pathlib import Path
import sys 

from .bridge import NodeRuntime

log = logging.getLogger(__name__)


BASE_DIR = Path(__file__).resolve().parent

def resource_path(relative_path):
    if getattr(sys, "frozen", False):
        return Path(sys._MEIPASS) / relative_path

    return BASE_DIR / relative_path
    
ICON_PATH = resource_path("domegleicon.png")

MEDIA_PERMISSIONS = {
    QWebEnginePermission.PermissionType.MediaAudioCapture,
    QWebEnginePermission.PermissionType.MediaVideoCapture,
    QWebEnginePermission.PermissionType.MediaAudioVideoCapture,
}


class ChatPage(QWebEnginePage):
    """Grants camera/microphone to our own loopback origin, denies the rest."""

    def __init__(self, allowed_origin: str, parent=None):
        super().__init__(parent)
        self._allowed_origin = allowed_origin
        # Qt 6.8+ routes permissions through QWebEnginePermission; older builds
        # still use featurePermissionRequested.
        if hasattr(self, "permissionRequested"):
            self.permissionRequested.connect(self._on_permission)
        elif hasattr(self, "featurePermissionRequested"):
            self.featurePermissionRequested.connect(self._on_legacy_permission)

    def _origin_ok(self, url: QUrl) -> bool:
        return url.host() in {"127.0.0.1", "localhost"}

    def _on_permission(self, permission: QWebEnginePermission) -> None:
        if permission.permissionType() in MEDIA_PERMISSIONS and self._origin_ok(permission.origin()):
            permission.grant()
        else:
            permission.deny()

    def _on_legacy_permission(self, origin: QUrl, feature) -> None:
        media = {
            QWebEnginePage.Feature.MediaAudioCapture,
            QWebEnginePage.Feature.MediaVideoCapture,
            QWebEnginePage.Feature.MediaAudioVideoCapture,
        }
        policy = (
            QWebEnginePage.PermissionPolicy.PermissionGrantedByUser
            if feature in media and self._origin_ok(origin)
            else QWebEnginePage.PermissionPolicy.PermissionDeniedByUser
        )
        self.setFeaturePermission(origin, feature, policy)

    def javaScriptConsoleMessage(self, level, message, line, source):
        # log.log(
        #     logging.WARNING if int(level) >= 2 else logging.DEBUG,
        #     "page[%s:%s] %s", source.rsplit("/", 1)[-1], line, message,
        # )
        
        levels = QWebEnginePage.JavaScriptConsoleMessageLevel

        if level == levels.ErrorMessageLevel:
            severity = logging.ERROR
        elif level == levels.WarningMessageLevel:
            severity = logging.WARNING
        else:
            severity = logging.DEBUG

        log.log(
            severity,
            "page[%s:%s] %s",
            source.rsplit("/", 1)[-1],
            line,
            message,
        )


    def acceptNavigationRequest(self, url: QUrl, nav_type, is_main_frame: bool) -> bool:
        # Keep the app on its own page; send anything else to the real browser.
        if is_main_frame and not self._origin_ok(url):
            QDesktopServices.openUrl(url)
            return False
        return True


class MainWindow(QMainWindow):
    def __init__(self, runtime: NodeRuntime):
        super().__init__()
        self.runtime = runtime
        self.setWindowTitle("Domegle")
        # self.resize(1180, 780)
        self.setMinimumSize(880, 560)
        self.setWindowIcon(QIcon(str(ICON_PATH)))

        self.view = QWebEngineView(self)
        self.page = ChatPage(runtime.static.base_url, self.view)
        self.view.setPage(self.page)
        self.setCentralWidget(self.view)

        settings = self.page.settings()
        settings.setAttribute(QWebEngineSettings.WebAttribute.PlaybackRequiresUserGesture, False)
        settings.setAttribute(QWebEngineSettings.WebAttribute.ScreenCaptureEnabled, True)
        settings.setAttribute(QWebEngineSettings.WebAttribute.FullScreenSupportEnabled, True)
        settings.setAttribute(QWebEngineSettings.WebAttribute.JavascriptCanAccessClipboard, True)
        settings.setAttribute(QWebEngineSettings.WebAttribute.JavascriptCanPaste, True)

        self.view.setUrl(QUrl(runtime.url))

    def closeEvent(self, event) -> None:
        self.view.setUrl(QUrl("about:blank"))
        self.runtime.stop()
        super().closeEvent(event)


def run_gui(runtime: NodeRuntime) -> int:
    from PySide6.QtWidgets import QApplication

    QApplication.setAttribute(Qt.ApplicationAttribute.AA_ShareOpenGLContexts, True)
    app = QApplication.instance() or QApplication([])
    app.setApplicationName("Domegle")
    app.setOrganizationName("Domegle")
    window = MainWindow(runtime)
    window.show()
    return app.exec()
