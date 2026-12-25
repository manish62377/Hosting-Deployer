import asyncio, hashlib, importlib, inspect, io, json, os, re, runpy, shlex, signal, sys, traceback
import urllib.request, zipfile
from importlib import metadata
from socketserver import ThreadingMixIn
from wsgiref.simple_server import WSGIServer, make_server

BASE = PROJECT = ""

class Log:
    def write(self, text):
        path = os.path.join(BASE, "app.log")
        if os.path.exists(path) and os.path.getsize(path) > 200000:
            open(path, "w").close()
        with open(path, "a", encoding="utf-8", errors="replace") as f:
            f.write(text)
        return len(text)
    def flush(self): pass
    def isatty(self): return False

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
                print("Skipped unsupported requirements line:", l)
        return [l for l in lines if l and l[0] not in "#-"]
    if read("pyproject.toml"):
        import tomllib
        return tomllib.loads(read("pyproject.toml")).get("project", {}).get("dependencies", [])
    return []

def fetch(url):
    with urllib.request.urlopen(url, timeout=60) as response:
        return response.read()

def config():
    try:
        return json.loads(read("deployer.json") or "{}")
    except ValueError as error:
        print("Ignoring invalid deployer.json:", error)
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
            if (not item.get("yanked") and re.search(r"py3-none-any\.whl$", item["filename"])
                    and SpecifierSet(python).contains("%d.%d.%d" % sys.version_info[:3])):
                return item
    raise RuntimeError("no pure-Python wheel (it needs native code or ships only source)")

def install(lines, settings):
    """Installs what it can. A failed package is reported and the rest continue."""
    from pip._vendor.packaging.requirements import Requirement
    target = os.path.join(BASE, "pydeps")
    os.makedirs(target, exist_ok=True)
    sys.path.insert(0, target)
    skip = {n.lower() for n in settings.get("skip", [])}
    replace = {k.lower(): v for k, v in settings.get("replace", {}).items()}
    queue, seen, failed = list(lines), set(), []
    while queue:
        line = queue.pop(0)
        try:
            req = Requirement(line)
            req = Requirement(replace.get(req.name.lower(), line))
            if req.name.lower() in skip or (req.marker and not req.marker.evaluate({"extra": ""})):
                continue
            key = (req.name.lower(), str(req.specifier), tuple(sorted(req.extras)))
            if key in seen:
                continue
            seen.add(key)
            try:
                found = req.specifier.contains(metadata.version(req.name), prereleases=True)
            except metadata.PackageNotFoundError:
                found = False
            if not found:
                print("Installing", req.name)
                item = wheel(req)
                data = fetch(item["url"])
                if hashlib.sha256(data).hexdigest() != item["digests"]["sha256"]:
                    raise RuntimeError("checksum mismatch")
                zipfile.ZipFile(io.BytesIO(data)).extractall(target)
                importlib.invalidate_caches()
            for need in metadata.requires(req.name) or []:
                dep = Requirement(need)
                if dep.marker:
                    if not any(dep.marker.evaluate({"extra": e}) for e in {"", *req.extras}):
                        continue
                    dep.marker = None
                queue.append(str(dep))
        except Exception as error:
            print(f"FAILED {line}: {error}")
            failed.append(line)
    if failed:
        print(f"{len(failed)} package(s) not installed: {', '.join(failed)}. Trying to start anyway.")

class Server(ThreadingMixIn, WSGIServer):
    daemon_threads = True

def serve(app):
    state("STARTING")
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
    print("Starting", entry)
    state("STARTING")
    result = runpy.run_path(path, run_name="__main__")
    if callable(result.get("app")):
        return serve(result["app"])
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
    sys.stdout = sys.stderr = Log()
    # Server runs outside the main thread, where signal handlers are not allowed
    signal.signal = quiet(signal.signal)
    signal.set_wakeup_fd = quiet(signal.set_wakeup_fd)
    try:
        os.environ.update(PORT="8080", HOST="127.0.0.1", HOME=base)
        os.chdir(PROJECT)
        sys.path.insert(0, PROJECT)
        print("Python", sys.version.split()[0])
        state("BUILDING")
        print("[1/3] Reading requirements")
        lines = requirements()
        print("[2/3] Installing", len(lines), "requirement(s)")
        if lines:
            install(lines, config())
        print("[3/3] Starting the project")
        asyncio.set_event_loop(asyncio.new_event_loop())
        start()
    except BaseException:
        traceback.print_exc()
        state("ERROR")
