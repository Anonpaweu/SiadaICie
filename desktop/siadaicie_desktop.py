"""
Desktop entrypoint for SiadaICie (Windows .exe & macOS .app).

Starts the local FastAPI backend on 127.0.0.1:<free_port>, waits for /api/health,
opens the UI in a native OS window via pywebview (WebView2 on Windows, Cocoa WebKit
on macOS), and cleanly cancels active scans + shuts down the server on window close.
"""
import ctypes
import logging
import os
import socket
import subprocess
import sys
import threading
import time
import urllib.request
import webbrowser
from pathlib import Path
from typing import Optional

import uvicorn

from backend.app.db.database import get_user_data_dir
from backend.app.main import app as fastapi_app
from backend.app.main import global_scan_tracker

HOST = "127.0.0.1"
PREFERRED_PORT = 8000


def _get_user_data_dir() -> Path:
    return get_user_data_dir()


def _get_log_file() -> Path:
    log_dir = _get_user_data_dir() / "logs"
    log_dir.mkdir(parents=True, exist_ok=True)
    return log_dir / "desktop.log"


def _setup_logging() -> Path:
    log_file = _get_log_file()
    logging.basicConfig(
        level=logging.INFO,
        format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
        handlers=[logging.FileHandler(log_file, encoding="utf-8")],
    )
    return log_file


def _show_startup_error_dialog(title: str, message: str) -> None:
    """Displays a native OS error dialog instead of exiting silently."""
    try:
        if sys.platform == "win32":
            # 0x10 = MB_ICONERROR, 0x0 = MB_OK
            ctypes.windll.user32.MessageBoxW(0, message, title, 0x10)
            return
        if sys.platform == "darwin":
            escaped_msg = message.replace("\\", "\\\\").replace('"', '\\"')
            escaped_title = title.replace("\\", "\\\\").replace('"', '\\"')
            script = (
                f'display dialog "{escaped_msg}" with title "{escaped_title}" '
                f'with icon stop buttons {{"OK"}} default button "OK"'
            )
            subprocess.run(["osascript", "-e", script], check=False, timeout=30)
            return
    except Exception:
        pass

    try:
        import tkinter as tk
        from tkinter import messagebox

        root = tk.Tk()
        root.withdraw()
        messagebox.showerror(title, message)
        root.destroy()
        return
    except Exception:
        pass

    sys.stderr.write(f"{title}\n{message}\n")


def _find_free_port(preferred: int = PREFERRED_PORT) -> int:
    for port in (preferred, 0):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                s.bind((HOST, port))
                return int(s.getsockname()[1])
            except OSError:
                continue
    return 8765


def _wait_for_server(url: str, timeout_s: float = 20.0, server_error_ref: Optional[list] = None) -> bool:
    deadline = time.monotonic() + timeout_s
    health_url = f"{url}/api/health"
    while time.monotonic() < deadline:
        if server_error_ref and server_error_ref[0] is not None:
            return False
        try:
            with urllib.request.urlopen(health_url, timeout=1.5) as resp:
                if resp.status == 200:
                    return True
        except Exception:
            time.sleep(0.15)
    return False


def main() -> None:
    log_file = _setup_logging()
    logger = logging.getLogger("siadaicie.desktop")

    port = _find_free_port(PREFERRED_PORT)
    url = f"http://{HOST}:{port}"
    logger.info("Starting SiadaICie desktop server at %s (platform=%s)", url, sys.platform)

    config = uvicorn.Config(
        app=fastapi_app,
        host=HOST,
        port=port,
        log_config=None,
        access_log=False,
    )
    server = uvicorn.Server(config)
    server_error_ref: list = [None]

    def _run_server() -> None:
        try:
            server.run()
        except Exception as exc:
            server_error_ref[0] = exc
            logger.exception("Local FastAPI server crashed during startup: %s", exc)

    server_thread = threading.Thread(target=_run_server, name="uvicorn-server", daemon=True)
    server_thread.start()

    if not _wait_for_server(url, timeout_s=20.0, server_error_ref=server_error_ref):
        err_detail = str(server_error_ref[0]) if server_error_ref[0] else "Przekroczono limit czasu uruchomienia (20 s)."
        logger.error("Local server failed to start: %s", err_detail)
        dialog_msg = (
            "Nie udało się uruchomić lokalnego serwera SiadaICie.\n\n"
            f"Przyczyna: {err_detail}\n\n"
            "Upewnij się, że zapora/antywirus nie blokuje połączeń lokalnych (127.0.0.1) "
            "oraz że folder aplikacji został w całości rozpakowany.\n\n"
            f"Szczegóły znajdziesz w pliku logów:\n{log_file}"
        )
        _show_startup_error_dialog("SiadaICie - błąd uruchamiania", dialog_msg)
        sys.exit(1)

    storage_dir = _get_user_data_dir() / "webview"
    storage_dir.mkdir(parents=True, exist_ok=True)

    try:
        import webview

        gui_backend = "edgechromium" if sys.platform == "win32" else ("cocoa" if sys.platform == "darwin" else None)
        logger.info("Opening native desktop window for %s (gui=%s)", url, gui_backend)
        webview.create_window(
            title="SiadaICie",
            url=url,
            width=1280,
            height=860,
            min_size=(420, 640),
            background_color="#0b0e14",
        )
        start_kwargs = {
            "private_mode": False,
            "storage_path": str(storage_dir),
        }
        if gui_backend:
            start_kwargs["gui"] = gui_backend
        webview.start(**start_kwargs)
    except Exception as exc:
        logger.warning("Native desktop window failed (%s), falling back to system browser", exc)
        webbrowser.open(url)
        try:
            server_thread.join()
        except KeyboardInterrupt:
            pass

    logger.info("App window closed, cancelling active scans and shutting down local server.")
    try:
        global_scan_tracker.cancel()
    except Exception:
        pass
    server.should_exit = True
    server_thread.join(timeout=4.0)


if __name__ == "__main__":
    main()
