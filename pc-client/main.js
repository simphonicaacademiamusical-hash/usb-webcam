const { app, BrowserWindow, ipcMain } = require('electron');
const { spawn } = require('child_process');
const fs = require('fs');
const path = require('path');

const PY = path.join(__dirname, 'venv', 'Scripts', 'python.exe');
const SCRIPT = path.join(__dirname, 'bridge.py');

let win = null;
let bridge = null;

function send(channel, data) {
  if (win && !win.isDestroyed()) win.webContents.send(channel, data);
}

function lineReader(cb) {
  let buf = '';
  return (chunk) => {
    buf += chunk.toString('utf8');
    const lines = buf.split(/\r?\n/);
    buf = lines.pop();
    lines.forEach((l) => {
      if (l.trim()) cb(l);
    });
  };
}

function handleLine(line) {
  send('log', line);
  if (line.includes('Conectado ao celular')) send('status', 'connected');
  else if (line.includes('Aguardando o celular')) send('status', 'waiting');
}

function createWindow() {
  win = new BrowserWindow({
    width: 520,
    height: 620,
    autoHideMenuBar: true,
    title: 'USB Webcam',
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
    },
  });
  win.loadFile('index.html');
}

ipcMain.handle('start', (_e, opts) => {
  if (bridge) return { ok: true };
  if (!fs.existsSync(PY)) {
    return { ok: false, error: 'Python do ambiente virtual não encontrado: ' + PY };
  }
  const args = ['-u', SCRIPT];
  if (opts && opts.vcam) args.push('--vcam');

  bridge = spawn(PY, args, {
    cwd: __dirname,
    windowsHide: true,
    env: { ...process.env, PYTHONIOENCODING: 'utf-8' },
  });
  bridge.stdout.on('data', lineReader(handleLine));
  bridge.stderr.on('data', lineReader(handleLine));
  bridge.on('error', (err) => {
    send('log', 'Erro: ' + err.message);
    bridge = null;
    send('status', 'stopped');
  });
  bridge.on('exit', (code) => {
    bridge = null;
    send('log', 'Ponte encerrada (código ' + code + ')');
    send('status', 'stopped');
  });
  return { ok: true };
});

ipcMain.handle('stop', () => {
  if (bridge) bridge.kill();
});

app.whenReady().then(createWindow);
app.on('before-quit', () => {
  if (bridge) bridge.kill();
});
app.on('window-all-closed', () => app.quit());
