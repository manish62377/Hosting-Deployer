import asyncio
import datetime
import hashlib
import importlib
import inspect
import io
import json
import os
import re
import runpy
import shlex
import signal
import sys
import time
import traceback
import urllib.request
import zipfile
from importlib import metadata
from socketserver import ThreadingMixIn
from wsgiref.simple_server import WSGIServer, make_server

BASE = PROJECT = ""

PY_ALIASES = {
    "cv2": "opencv-python",
    "pil": "pillow",
    "yaml": "pyyaml",
    "bs4": "beautifulsoup4",
    "dotenv": "python-dotenv",
    "sklearn": "scikit-learn",
    "jwt": "pyjwt",
    "crypto": "pycryptodome",
    "flask_cors": "flask-cors",
    "dateutil": "python-dateutil",
}


class AppLog:
    def write(self, text):
        path = os.path.join(BASE, "app.log")
        if os.path.exists(path) and os.path.getsize(path) > 250000:
            open(path, "w").close()
        with open(path, "a", encoding="utf-8", errors="replace") as f:
            f.write(text)
        return len(text)

    def flush(self):
        pass

    def isatty(self):
        return False


def log_term(tag, message):
    try:
        path = os.path.join(BASE, "terminal.log")
        if os.path.exists(path) and os.path.getsize(path) > 250000:
            with open(path, "w", encoding="utf-8") as f:
                f.write("[log rotated]\n")
        ts = datetime.datetime.now().strftime("%H:%M:%S")
        with open(path, "a", encoding="utf-8", errors="replace") as f:
            for line in str(message).rstrip().splitlines() or [""]:
                f.write(f"[{ts}] [{tag}] {line}\n")
    except Exception:
        pass


def auto_retry_enabled():
    try:
        return open(os.path.join(BASE, "auto_retry"), encoding="utf-8").read().strip() != "0"
    except Exception:
        return True


def state(name):
    with open(os.path.join(BASE, "state"), "w") as f:
        f.write(f"{name} {os.getpid()}")


def read(name):
    path = os.path.join(PROJECT, name)
    if not os.path.isfile(path):
        return ""
    with open(path, encoding="utf-8-sig", errors="replace") as f:
        return f.read()


def requirements():
    if read("requirements.txt"):
        lines = [re.split(r"\s+#", l.strip())[0] for l in read("requirements.txt").splitlines()]
        for l in lines:
            if l.startswith("-"):
                log_term("WARN", f"Skipped unsupported requirements line: {l}")
        return [l for l in lines if l and l[0] not in "#-"]
    if read("pyproject.toml"):
        import tomllib
        return tomllib.loads(read("pyproject.toml")).get("project", {}).get("dependencies", [])
    return []


def fetch(url):
    last_err = None
    attempts = 3 if auto_retry_enabled() else 1
    for i in range(1, attempts + 1):
        try:
            with urllib.request.urlopen(url, timeout=45) as response:
                return response.read()
        except Exception as err:
            last_err = err
            if i < attempts:
                wait = 1.5 * i
                log_term("RETRY", f"Download failed ({err}); retrying {i + 1}/{attempts} in {wait}s...")
                time.sleep(wait)
    raise last_err


def config():
    try:
        return json.loads(read("deployer.json") or "{}")
    except ValueError as error:
        log_term("WARN", f"Ignoring invalid deployer.json: {error}")
        return {}


def wheel(req):
    """Newest pure-Python wheel on PyPI that satisfies the requirement."""
    from pip._vendor.packaging.version import Version, InvalidVersion
    from pip._vendor.packaging.specifiers import SpecifierSet
    releases = json.loads(fetch(f"https://pypi.org/pypi/{req.name}/json"))["releases"]
    versions = []
    for text in releases:
        try:
            versions.append((Version(text), text))
        except InvalidVersion:
            pass
    allowed = set(req.specifier.filter([v for v, _ in versions]))
    for version, text in sorted(versions, reverse=True):
        for item in releases[text] if version in allowed else []:
            python = item.get("requires_python") or ""
            if (
                not item.get("yanked")
                and re.search(r"py3-none-any\.whl$", item["filename"])
                and SpecifierSet(python).contains("%d.%d.%d" % sys.version_info[:3])
            ):
                return item
    raise RuntimeError("no pure-Python wheel (native C/Rust code is unsupported in embedded Python)")


def install_one_line(line, target, settings):
    from pip._vendor.packaging.requirements import Requirement
    replace = {k.lower(): v for k, v in settings.get("replace", {}).items()}
    req = Requirement(line)
    req = Requirement(replace.get(req.name.lower(), line))
    try:
        found = req.specifier.contains(metadata.version(req.name), prereleases=True)
    except metadata.PackageNotFoundError:
        found = False
    if not found:
        log_term("PIP", f"Installing {req.name}")
        item = wheel(req)
        data = fetch(item["url"])
        if hashlib.sha256(data).hexdigest() != item["digests"]["sha256"]:
            raise RuntimeError("checksum mismatch")
        zipfile.ZipFile(io.BytesIO(data)).extractall(target)
        importlib.invalidate_caches()
    return req


def install(lines, settings):
    """Installs pure-Python packages with retries. Reports failed packages cleanly."""
    from pip._vendor.packaging.requirements import Requirement
    target = os.path.join(BASE, "pydeps")
    os.makedirs(target, exist_ok=True)
    if target not in sys.path:
        sys.path.insert(0, target)
    skip = {n.lower() for n in settings.get("skip", [])}
    queue, seen, failed = list(lines), set(), []
    while queue:
        line = queue.pop(0)
        try:
            req = Requirement(line)
            if req.name.lower() in skip or (req.marker and not req.marker.evaluate({"extra": ""})):
                continue
            key = (req.name.lower(), str(req.specifier), tuple(sorted(req.extras)))
            if key in seen:
                continue
            seen.add(key)
            installed_req = install_one_line(line, target, settings)
            for need in metadata.requires(installed_req.name) or []:
                dep = Requirement(need)
                if dep.marker:
                    if not any(dep.marker.evaluate({"extra": e}) for e in {"", *installed_req.extras}):
                        continue
                    dep.marker = None
                queue.append(str(dep))
        except Exception as error:
            log_term("DIAG:PIP_FAIL", f"Failed '{line}': {error}")
            failed.append(line)
    if failed:
        log_term("REPLY", f"{len(failed)} package(s) could not be installed: {', '.join(failed)}. Trying to start anyway.")


class Server(ThreadingMixIn, WSGIServer):
    daemon_threads = True


def serve(app):
    state("STARTING")
    log_term("START", "Serving Python app on http://127.0.0.1:8080")
    if inspect.iscoroutinefunction(app) or inspect.iscoroutinefunction(getattr(app, "__call__", None)):
        import uvicorn
        uvicorn.run(app, host="127.0.0.1", port=8080)
    else:
        make_server("127.0.0.1", 8080, app, server_class=Server).serve_forever()


def start():
    web = re.search(r"^web:\s*(.+)$", read("Procfile"), re.M)
    args = shlex.split(web.group(1)) if web else []
    if args and args[0] in ("uvicorn", "gunicorn"):
        target = next((a for a in args[1:] if re.fullmatch(r"[\w.]+:\w+", a)), None)
        if not target:
            raise RuntimeError("Procfile needs module:app")
        module, name = target.split(":")
        return serve(getattr(importlib.import_module(module), name))
    if args and args[0] == "flask":
        app_flag = None
        if "--app" in args:
            i = args.index("--app")
            if i + 1 < len(args):
                app_flag = args[i + 1]
        if app_flag:
            mod = app_flag.replace(".py", "")
            return serve(getattr(importlib.import_module(mod), "app"))
    if config().get("start"):
        args = ["python", config()["start"]]
    if len(args) > 1 and args[0].startswith("python") and args[1].endswith(".py"):
        entry = args[1]
    else:
        entry = next((n for n in ("main.py", "app.py", "server.py", "bot.py", "run.py") if read(n)), None)
    if not entry:
        raise RuntimeError("No main.py, app.py, server.py, bot.py, run.py or Procfile found")
    path = os.path.join(PROJECT, entry)
    sys.argv = [path]
    log_term("START", f"Launching Python entry: {entry}")
    print("Starting", entry)
    state("STARTING")
    result = runpy.run_path(path, run_name="__main__")
    if callable(result.get("app")):
        return serve(result["app"])
    log_term("OK", "Script finished cleanly.")
    print("Script finished.")
    state("STOPPED")


def quiet(function):
    def wrapper(*args):
        try:
            return function(*args)
        except ValueError:
            return None
    return wrapper


def run(base):
    global BASE, PROJECT
    BASE, PROJECT = base, os.path.join(base, "project")
    sys.stdout = sys.stderr = AppLog()
    signal.signal = quiet(signal.signal)
    signal.set_wakeup_fd = quiet(signal.set_wakeup_fd)
    try:
        os.environ.update(PORT="8080", HOST="127.0.0.1", HOME=base, PIP_NO_INPUT="1")
        os.chdir(PROJECT)
        sys.path.insert(0, PROJECT)
        target = os.path.join(BASE, "pydeps")
        os.makedirs(target, exist_ok=True)
        if target not in sys.path:
            sys.path.insert(0, target)
        log_term("PYTHON", f"Runtime Python {sys.version.split()[0]}")
        state("BUILDING")
        lines = requirements()
        log_term("BUILD", f"Found {len(lines)} requirement(s)")
        if lines:
            install(lines, config())
        asyncio.set_event_loop(asyncio.new_event_loop())

        # Bounded auto-fix for missing modules at startup (up to 2 attempts)
        tried = set()
        for attempt in range(3):
            try:
                start()
                return
            except ModuleNotFoundError as err:
                raw_mod = (getattr(err, "name", "") or "").split(".")[0]
                pkg = PY_ALIASES.get(raw_mod.lower(), raw_mod)
                log_term("DIAG:PY_MISSING_MODULE", f"Module '{raw_mod}' missing.")
                if not auto_retry_enabled() or not pkg or pkg in tried or attempt == 2:
                    log_term("REPLY", f"Module '{raw_mod}' install nahi ho saka. Pure-Python wheel check karein.")
                    raise
                tried.add(pkg)
                log_term("AUTO-FIX", f"Installing missing PyPI package '{pkg}' and retrying start...")
                install_one_line(pkg, target, config())
    except BaseException:
        tb = traceback.format_exc()
        print(tb)
        log_term("ERROR", tb.splitlines()[-1] if tb.splitlines() else "Python error")
        state("ERROR")
