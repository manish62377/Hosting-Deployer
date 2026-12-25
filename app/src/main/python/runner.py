import asyncio, importlib, inspect, os, re, runpy, shlex, signal, sys, traceback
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

def install(lines):
    """Installs only what the app does not already have. Pure-Python wheels only."""
    from pip._internal.cli.main import main as pip
    from pip._vendor.packaging.requirements import Requirement
    target = os.path.join(BASE, "pydeps")
    os.makedirs(target, exist_ok=True)
    sys.path.insert(0, target)
    queue, seen = [Requirement(l) for l in lines], set()
    while queue:
        req = queue.pop(0)
        if req.marker and not req.marker.evaluate({"extra": ""}):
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
            spec = req.name + str(req.specifier)
            if pip(["install", "--no-deps", "--only-binary=:all:", "--platform", "any",
                    "--implementation", "py", "--python-version", "3.11", "--no-compile",
                    "--upgrade", "--target", target, spec]) != 0:
                raise RuntimeError(f"Cannot install {spec}. It may need native code that is not available on Android.")
            importlib.invalidate_caches()
        for line in metadata.requires(req.name) or []:
            dep = Requirement(line)
            if dep.marker:
                if not any(dep.marker.evaluate({"extra": e}) for e in {"", *req.extras}):
                    continue
                dep.marker = None
            queue.append(dep)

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
        lines = requirements()
        if lines:
            install(lines)
        asyncio.set_event_loop(asyncio.new_event_loop())
        start()
    except BaseException:
        traceback.print_exc()
        state("ERROR")
