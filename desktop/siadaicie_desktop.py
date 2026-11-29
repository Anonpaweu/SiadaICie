"""
Desktop entrypoint for SiadaICie (Windows .exe).

Starts the local FastAPI backend on 127.0.0.1:<free_port>, waits for /api/health,
opens the UI in a dedicated Microsoft Edge or Google Chrome app window (no address bar),
and shuts down the local server cleanly when the user closes the window.
"""
import logging
import os
import shutil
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

from backend.app.main import app as fastapi_app

HOST = "127.0.0.1"
PREFERRED_PORT = 8000


def _setup_logging() -> None:
    log_dir = Path(os.environ.get("LOCALAPPDATA") or Path.home()) / "SiadaICie" / "logs"
    log_dir.mkdir(parents=True, exist_ok=True)
    log_file = log_dir / "desktop.log"
    logging.basicConfig(
        level=logging.INFO,
        format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
        handlers=[logging.FileHandler(log_file, encoding="utf-8")],
    )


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


def _wait_for_server(url: str, timeout_s: float = 20.0) -> bool:
    deadline = time.monotonic() + timeout_s
    health_url = f"{url}/api/health"
    while time.monotonic() < deadline:
        try:
            with urllib.request.urlopen(health_url, timeout=1.5) as resp:
                if resp.status == 200:
                    return True
        except Exception:
            time.sleep(0.15)
    return False


def _find_chromium_browser() -> Optional[str]:
    candidates = [
        os.path.expandvars(r"%ProgramFiles(x86)%\Microsoft\Edge\Application\msedge.exe"),
        os.path.expandvars(r"%ProgramFiles%\Microsoft\Edge\Application\msedge.exe"),
        os.path.expandvars(r"%ProgramFiles%\Google\Chrome\Application\chrome.exe"),
        os.path.expandvars(r"%ProgramFiles(x86)%\Google\Chrome\Application\chrome.exe"),
        os.path.expandvars(r"%LocalAppData%\Google\Chrome\Application\chrome.exe"),
        shutil.which("msedge"),
        shutil.which("chrome"),
    ]
    for path in candidates:
        if path and os.path.isfile(path):
            return path
    return None


def main() -> None:
    _setup_logging()
    logger = logging.getLogger("siadaicie.desktop")

    port = _find_free_port(PREFERRED_PORT)
    url = f"http://{HOST}:{port}"
    logger.info("Starting SiadaICie desktop server at %s", url)

    config = uvicorn.Config(
        app=fastapi_app,
        host=HOST,
        port=port,
        log_config=None,
        access_log=False,
    )
    server = uvicorn.Server(config)

    server_thread = threading.Thread(target=server.run, name="uvicorn-server", daemon=True)
    server_thread.start()

    if not _wait_for_server(url, timeout_s=20.0):
        logger.error("Local server failed to start within timeout.")
        sys.exit(1)

    browser_exe = _find_chromium_browser()
    profile_dir = Path(os.environ.get("LOCALAPPDATA") or Path.home()) / "SiadaICie" / "app-window"
    profile_dir.mkdir(parents=True, exist_ok=True)

    if browser_exe:
        cmd = [
            browser_exe,
            f"--app={url}",
            f"--user-data-dir={profile_dir}",
            "--window-size=1280,860",
            "--no-first-run",
            "--no-default-browser-check",
        ]
        logger.info("Launching desktop app window via %s", browser_exe)
        try:
            proc = subprocess.Popen(cmd)
            proc.wait()
        except Exception as exc:
            logger.warning("Dedicated app window failed (%s), falling back to default browser", exc)
            webbrowser.open(url)
            server_thread.join()
    else:
        logger.info("No Edge/Chrome found, opening default system browser")
        webbrowser.open(url)
        try:
            server_thread.join()
        except KeyboardInterrupt:
            pass

    logger.info("App window closed, shutting down local server.")
    server.should_exit = True
    server_thread.join(timeout=4.0)


if __name__ == "__main__":
    main()
