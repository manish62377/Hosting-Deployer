const fs = require('fs');
const path = require('path');
const util = require('util');

// --- Node 18 compatibility polyfills (for undici@7 / modern packages on nodejs-mobile v18.20.4) ---
if (typeof globalThis.File === 'undefined') {
  try {
    const { File } = require('buffer');
    if (File) globalThis.File = File;
  } catch {}
}
if (typeof String.prototype.isWellFormed !== 'function') {
  Object.defineProperty(String.prototype, 'isWellFormed', {
    configurable: true,
    writable: true,
    value: function isWellFormed() {
      const s = String(this);
      for (let i = 0; i < s.length; i++) {
        const c = s.charCodeAt(i);
        if (c >= 0xD800 && c <= 0xDBFF) {
          if (i + 1 >= s.length) return false;
          const next = s.charCodeAt(i + 1);
          if (next < 0xDC00 || next > 0xDFFF) return false;
          i++;
        } else if (c >= 0xDC00 && c <= 0xDFFF) {
          return false;
        }
      }
      return true;
    }
  });
}
if (typeof String.prototype.toWellFormed !== 'function') {
  Object.defineProperty(String.prototype, 'toWellFormed', {
    configurable: true,
    writable: true,
    value: function toWellFormed() {
      const s = String(this);
      let out = '';
      for (let i = 0; i < s.length; i++) {
        const c = s.charCodeAt(i);
        if (c >= 0xD800 && c <= 0xDBFF) {
          const next = i + 1 < s.length ? s.charCodeAt(i + 1) : 0;
          if (next >= 0xDC00 && next <= 0xDFFF) {
            out += s[i] + s[i + 1];
            i++;
          } else {
            out += '\uFFFD';
          }
        } else if (c >= 0xDC00 && c <= 0xDFFF) {
          out += '\uFFFD';
        } else {
          out += s[i];
        }
      }
      return out;
    }
  });
}

const base = process.env.BASE_DIR || path.resolve(__dirname, '..');
const dir = path.join(base, 'project');
const appLog = path.join(base, 'app.log');
const termLog = path.join(base, 'terminal.log');
const stateFile = path.join(base, 'state');
const installedFile = path.join(base, 'installed');
const retryFile = path.join(base, 'npm_retry');
const installPkgFile = path.join(base, 'auto_install_pkg');
const autoRetryEnabled = (() => {
  try { return fs.readFileSync(path.join(base, 'auto_retry'), 'utf8').trim() !== '0'; } catch { return true; }
})();

const MAX_LOG = 250000;
const ts = () => new Date().toTimeString().slice(0, 8);

const appendSafe = (file, line) => {
  try {
    if (fs.existsSync(file) && fs.statSync(file).size > MAX_LOG) fs.writeFileSync(file, '[log rotated]\n');
    fs.appendFileSync(file, line + '\n');
  } catch {}
};

const logApp = (...a) => appendSafe(appLog, util.format(...a));
const logTerm = (tag, ...a) => appendSafe(termLog, `[${ts()}] [${tag}] ${util.format(...a)}`);
const setState = s => { try { fs.writeFileSync(stateFile, `${s} ${process.pid}`); } catch {} };

const getRetry = () => { try { return parseInt(fs.readFileSync(retryFile, 'utf8').trim(), 10) || 0; } catch { return 0; } };
const setRetry = n => { try { fs.writeFileSync(retryFile, String(n)); } catch {} };
const clearRetry = () => { try { if (fs.existsSync(retryFile)) fs.unlinkSync(retryFile); } catch {} };

let buildBuf = '';
let inBuildMode = false;

const routeWrite = (...a) => {
  const msg = util.format(...a);
  if (inBuildMode) {
    if (buildBuf.length < 16000) buildBuf += msg + '\n';
    logTerm('NPM', msg);
  } else {
    logApp(msg);
  }
};

for (const k of ['log', 'info', 'warn', 'error']) console[k] = routeWrite;
for (const s of [process.stdout, process.stderr]) {
  s.write = d => {
    const txt = String(d).trimEnd();
    if (txt) routeWrite(txt);
    return true;
  };
}

function diagnoseText(text) {
  const lower = String(text || '').toLowerCase();
  const miss = String(text || '').match(/Cannot find module ['"]([^'"]+)['"]/);
  if (miss) {
    const mod = miss[1];
    if (!mod.startsWith('.') && !mod.startsWith('/')) {
      const pkg = mod.startsWith('@') ? mod.split('/').slice(0, 2).join('/') : mod.split('/')[0];
      return { code: 'NODE_MISSING_MODULE', pkg, msg: `Missing npm package '${pkg}'.`, reply: `Auto-fix: '${pkg}' install karke dubara start karenge.` };
    }
    return { code: 'NODE_MISSING_FILE', msg: `Local file '${mod}' nahi mili.`, reply: 'Check repo structure and require path.' };
  }
  if (lower.includes('file is not defined')) {
    return { code: 'NODE18_COMPAT', msg: 'Package Node 20+ ka File API maang raha hai (app mein Node 18.20.4 hai).', reply: 'Fix: package.json mein overrides se cheerio@1.0.0-rc.12 ya undici@6 pin karein.' };
  }
  if (lower.includes('eaddrinuse')) {
    return { code: 'PORT_BUSY', msg: 'Port 8080 pehle se busy hai.', reply: 'Auto-fix: Purana process band karke Restart karein.' };
  }
  if (lower.includes('eresolve') || lower.includes('peer dep')) {
    return { code: 'NPM_ERESOLVE', retry: true, msg: 'Peer dependency conflict mila.', reply: 'Auto-fix: --legacy-peer-deps se retry kar rahe hain.' };
  }
  if (lower.includes('etimedout') || lower.includes('econnreset') || lower.includes('enotfound') || lower.includes('socket hang up')) {
    return { code: 'NETWORK', retry: true, msg: 'Network error / timeout.', reply: 'Auto-retry: Thodi der baad dubara install karenge.' };
  }
  if (lower.includes('syntaxerror') || lower.includes('referenceerror')) {
    return { code: 'CODE_ERROR', msg: 'JavaScript syntax/runtime error.', reply: 'Server Logs dekhein — yeh code error auto-retry se fix nahi hota.' };
  }
  return { code: 'UNKNOWN', msg: String(text || '').split('\n').filter(Boolean).slice(-1)[0] || 'Unknown error', reply: 'Terminal Logs aur Server Logs dono check karein.' };
}

function handleRuntimeCrash(err) {
  const txt = String(err?.stack || err?.message || err);
  logApp('ERROR:', txt);
  const d = diagnoseText(txt);
  logTerm(`DIAG:${d.code}`, d.msg);
  logTerm('REPLY', d.reply);

  if (autoRetryEnabled && d.code === 'NODE_MISSING_MODULE' && d.pkg) {
    const attempt = getRetry();
    if (attempt < 2) {
      setRetry(attempt + 1);
      try { fs.writeFileSync(installPkgFile, d.pkg); } catch {}
      logTerm('AUTO-FIX', `Scheduling auto-install for missing package '${d.pkg}' (attempt ${attempt + 1}/2)`);
      setState('RETRY');
      process.exit(1);
    }
  }
  setState('ERROR');
  process.exit(1);
}

process.on('uncaughtException', handleRuntimeCrash);
process.on('unhandledRejection', handleRuntimeCrash);

function resolveStartSpec(pkg) {
  const raw = String(pkg.scripts?.start || '').trim();
  const env = {};
  const nodeArgs = [];
  let entry = '';

  if (raw) {
    // Support scripts like: "HOST=0.0.0.0 PORT=3000 node --max-old-space-size=256 ./src/server.js"
    const parts = raw.split(/\s+/);
    let idx = 0;
    while (idx < parts.length && /^[A-Za-z_][A-Za-z0-9_]*=/.test(parts[idx])) {
      const eq = parts[idx].indexOf('=');
      env[parts[idx].slice(0, eq)] = parts[idx].slice(eq + 1);
      idx++;
    }
    if (parts[idx] === 'node') {
      idx++;
      while (idx < parts.length && parts[idx].startsWith('-')) {
        nodeArgs.push(parts[idx]);
        idx++;
      }
      if (parts[idx]) entry = parts[idx];
    } else if (parts[idx]) {
      logTerm('WARN', `Unsupported start command "${raw}"; falling back to main/default entry file.`);
    }
  }

  if (!entry || !fs.existsSync(path.resolve(dir, entry))) {
    const candidates = [pkg.main, 'server.js', 'index.js', 'app.js', 'main.js'].filter(Boolean);
    entry = candidates.find(c => fs.existsSync(path.resolve(dir, c))) || '';
  }

  return { env, nodeArgs, entry };
}

try {
  const pkgPath = path.join(dir, 'package.json');
  if (!fs.existsSync(pkgPath)) {
    throw new Error('package.json not found in project root');
  }
  const pkg = JSON.parse(fs.readFileSync(pkgPath, 'utf8'));

  Object.assign(process.env, {
    PORT: '8080',
    HOST: '127.0.0.1',
    HOME: base,
    CI: '1',
    npm_config_yes: 'true',
    npm_config_audit: 'false',
    npm_config_fund: 'false'
  });
  process.chdir(dir);

  // Case 1: Auto-install a single missing package requested by AutoHealer
  if (fs.existsSync(installPkgFile)) {
    const missingPkg = fs.readFileSync(installPkgFile, 'utf8').trim();
    try { fs.unlinkSync(installPkgFile); } catch {}
    if (missingPkg) {
      inBuildMode = true;
      setState('BUILDING');
      logTerm('AUTO-FIX', `$ npm install ${missingPkg} --legacy-peer-deps --no-audit --no-fund --no-bin-links --ignore-scripts`);
      process.on('exit', c => {
        if (c === 0) {
          logTerm('OK', `Installed '${missingPkg}'. Restarting server...`);
          setState('BUILT');
        } else {
          const d = diagnoseText(buildBuf);
          logTerm(`DIAG:${d.code}`, d.msg);
          logTerm('REPLY', d.reply);
          setState('ERROR');
        }
      });
      process.argv = ['node', 'npm', 'install', missingPkg, '--omit=dev', '--legacy-peer-deps', '--ignore-scripts', '--no-bin-links', '--no-audit', '--no-fund', '--cache', path.join(base, 'cache')];
      require(path.join(__dirname, 'npm', 'bin', 'npm-cli.js'));
      return;
    }
  }

  // Case 2: Initial dependency installation with bounded multi-strategy auto-retry
  const hasDeps = Object.keys(pkg.dependencies || {}).length > 0;
  if (hasDeps && !fs.existsSync(installedFile) && !fs.existsSync(path.join(dir, 'node_modules'))) {
    inBuildMode = true;
    const attempt = getRetry();
    const args = ['node', 'npm', 'install', '--omit=dev', '--no-audit', '--no-fund', '--cache', path.join(base, 'cache')];
    if (attempt === 0) {
      args.push('--no-bin-links', '--ignore-scripts');
      logTerm('BUILD', 'Installing Node.js dependencies (attempt 1/3)...');
    } else if (attempt === 1) {
      args.push('--legacy-peer-deps', '--no-bin-links', '--ignore-scripts');
      logTerm('RETRY#2', 'Retrying npm install with --legacy-peer-deps (attempt 2/3)...');
    } else {
      args.push('--legacy-peer-deps', '--force', '--no-bin-links', '--ignore-scripts');
      logTerm('RETRY#3', 'Retrying npm install with --legacy-peer-deps --force (attempt 3/3)...');
    }
    setState('BUILDING');
    process.on('exit', c => {
      if (c === 0) {
        fs.writeFileSync(installedFile, '');
        clearRetry();
        logTerm('OK', 'Dependencies installed successfully. Starting server...');
        setState('BUILT');
      } else {
        const d = diagnoseText(buildBuf);
        logTerm(`DIAG:${d.code}`, d.msg);
        logTerm('REPLY', d.reply);
        if (autoRetryEnabled && attempt < 2) {
          setRetry(attempt + 1);
          logTerm('AUTO-FIX', `Scheduling retry ${attempt + 2}/3 automatically...`);
          setState('RETRY');
        } else {
          clearRetry();
          logTerm('ERROR', 'npm install failed after bounded retries.');
          setState('ERROR');
        }
      }
    });
    process.argv = args;
    require(path.join(__dirname, 'npm', 'bin', 'npm-cli.js'));
    return;
  }

  // Case 3: Start the Node.js server
  const spec = resolveStartSpec(pkg);
  if (!spec.entry) {
    throw new Error('No runnable Node.js entry file found (checked scripts.start, main, server.js, index.js, app.js, main.js)');
  }
  // Keep HOST/PORT bound cleanly for Android local preview (do not overwrite PORT if app requires 8080)
  for (const [k, v] of Object.entries(spec.env)) {
    if (k !== 'PORT' && k !== 'HOST') process.env[k] = v;
  }
  const entry = path.resolve(dir, spec.entry);
  clearRetry();
  setState('STARTING');
  logTerm('START', `Launching Node.js server: ${path.basename(entry)} on http://127.0.0.1:8080`);
  logApp('Starting ' + entry);
  process.argv = ['node', entry];
  require('module').runMain();
} catch (e) {
  handleRuntimeCrash(e);
}
