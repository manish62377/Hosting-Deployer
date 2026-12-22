const fs = require('fs'), path = require('path'), util = require('util');
const base = process.env.BASE_DIR || path.resolve(__dirname, '..');
const dir = path.join(base, 'project'), log = path.join(base, 'app.log');
const state = s => fs.writeFileSync(path.join(base, 'state'), `${s} ${process.pid}`);
const write = (...a) => { try { if (fs.existsSync(log) && fs.statSync(log).size > 200000) fs.writeFileSync(log, ''); fs.appendFileSync(log, util.format(...a) + '\n'); } catch {} };
for (const k of ['log', 'info', 'warn', 'error']) console[k] = write;
for (const s of [process.stdout, process.stderr]) s.write = d => { write(String(d).trimEnd()); return true; };
const fail = m => { write('ERROR:', m); state('ERROR'); process.exit(1); };
process.on('uncaughtException', e => fail(e.stack));
try {
  const pkg = JSON.parse(fs.readFileSync(path.join(dir, 'package.json'), 'utf8'));
  const ok = path.join(base, 'installed');
  Object.assign(process.env, { PORT: '8080', HOST: '127.0.0.1', HOME: base });
  process.chdir(dir);
  if (Object.keys(pkg.dependencies || {}).length && !fs.existsSync(ok) && !fs.existsSync('node_modules')) {
    state('BUILDING'); write('Installing dependencies...');
    process.on('exit', c => { if (c === 0) { fs.writeFileSync(ok, ''); state('BUILT'); } else state('ERROR'); });
    process.argv = ['node', 'npm', 'install', '--omit=dev', '--ignore-scripts', '--no-bin-links', '--no-audit', '--cache', path.join(base, 'cache')];
    require(path.join(__dirname, 'npm', 'bin', 'npm-cli.js'));
  } else {
    const m = (pkg.scripts?.start || '').match(/^node\s+(\S+)$/);
    if (pkg.scripts?.start && !m) fail('Unsupported start script. Use "node file.js".');
    const entry = path.resolve(m ? m[1] : pkg.main || 'index.js');
    state('STARTING'); write('Starting ' + entry);
    process.argv = ['node', entry];
    require('module').runMain();
  }
} catch (e) { fail(e.message); }
