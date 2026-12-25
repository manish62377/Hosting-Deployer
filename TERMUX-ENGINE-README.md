# Hosting Deployer – Optional Termux Engine

## What changed
- Added a separate launcher screen named **Termux Engine**.
- Added `TermuxBridge` using Termux's documented `com.termux.RUN_COMMAND` service and PendingIntent result callback.
- Added a bounded `bootstrap_repo.sh` that clones a GitHub HTTPS repository, installs Node/Python dependencies with at most one safe retry, starts a localhost server, and returns compact READY/ERROR status.
- `MainActivity.kt`, `NodeService.kt`, existing app runner assets, and the built-in Node/Python hosting flow are unchanged.

## One-time Termux setup
1. Install the official Termux app from a consistent source (F-Droid or the official GitHub release; do not mix signing sources).
2. Open Termux once and run:
   ```sh
   mkdir -p ~/.termux
   printf 'allow-external-apps=true\n' >> ~/.termux/termux.properties
   ```
   If the file already has the setting, edit it rather than adding duplicate entries. Restart Termux.
3. Android Settings -> Apps -> Hosting Deployer -> Permissions -> Additional permissions -> grant **Run commands in Termux environment**.
4. Open the separate **Termux Engine** launcher icon in Hosting Deployer.
5. Submit a public GitHub HTTPS repository URL.

## Supported repository layouts
- Node: `package.json` with `scripts.start`, or a `main` entry / `index.js`, `server.js`, `app.js`, `main.js`.
- Python: `requirements.txt` or `pyproject.toml`, plus `app.py`, `main.py`, or `server.py`.
- Server must listen on `127.0.0.1` (or `0.0.0.0`) and honor `PORT=8765`. Open `http://127.0.0.1:8765` on the same Android device.

## Safety/limits
- Only HTTPS GitHub URLs are accepted. Private repositories need a separately designed credential flow; no token is embedded in shell arguments.
- `CI=1`, `GIT_TERMINAL_PROMPT=0`, `npm_config_yes=true`, and `PIP_NO_INPUT=1` prevent common interactive prompts.
- `npm ci` falls back once to `npm install`; pip retries once with `--prefer-binary`. No unbounded retry loops.
- Clone/build/startup is bounded by a 15-minute watchdog; server readiness has a 45-second limit.
- Unknown prompts are not answered blindly. Interactive scripts may fail and return an error.
- The screen displays status, exit code, and localhost URL only; detailed build logs remain in Termux's `~/.hosting-deployer/server.log`.
- Termux must remain installed and Android may still stop background processes due to battery restrictions.
- Only run repositories you trust: dependency install scripts and project code execute in Termux under the Termux app's UID.

## Verification
- `bash -n app/src/main/assets/termux/bootstrap_repo.sh`
- Confirm `MainActivity.kt` and `NodeService.kt` have no diff from the original ZIP.
- Build with the project's existing GitHub Actions workflow.
- On device, grant the Termux permission and run a small Node/Express or Python HTTP server project.
