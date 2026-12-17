const $ = (id) => document.getElementById(id);

const labels = {
  stopped: 'Parado',
  starting: 'Iniciando...',
  waiting: 'Aguardando o celular (app transmitindo + cabo USB)',
  connected: 'Conectado ao celular',
};

function addLog(line) {
  const log = $('log');
  log.textContent += line + '\n';
  log.scrollTop = log.scrollHeight;
}

function setStatus(s) {
  $('dot').className = 'dot ' + s;
  $('statusText').textContent = labels[s] || s;
  const running = s !== 'stopped';
  $('btnStart').disabled = running;
  $('btnStop').disabled = !running;
  $('vcam').disabled = running;
}

$('btnStart').addEventListener('click', async () => {
  setStatus('starting');
  const r = await window.api.start({ vcam: $('vcam').checked });
  if (r && !r.ok) {
    addLog(r.error);
    setStatus('stopped');
  }
});

$('btnStop').addEventListener('click', () => window.api.stop());

$('btnCopy').addEventListener('click', async () => {
  await navigator.clipboard.writeText($('url').textContent);
  $('btnCopy').textContent = 'Copiado!';
  setTimeout(() => { $('btnCopy').textContent = 'Copiar'; }, 1500);
});

window.api.on('status', setStatus);
window.api.on('log', addLog);
setStatus('stopped');
