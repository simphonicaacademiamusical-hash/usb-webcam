const net = require('net');
const fs = require('fs');

const s = net.connect(5000, '127.0.0.1');
let buf = Buffer.alloc(0);
let frames = 0, audioBytes = 0, saved = false;

s.on('data', d => {
  buf = Buffer.concat([buf, d]);
  while (buf.length >= 5) {
    const type = buf[0];
    const len = buf.readUInt32BE(1);
    if (buf.length < 5 + len) break;
    const payload = buf.subarray(5, 5 + len);
    buf = buf.subarray(5 + len);
    if (type === 1) {
      frames++;
      if (!saved && frames === 10) {
        fs.writeFileSync('frame.jpg', payload);
        saved = true;
        console.log('frame.jpg salvo');
      }
    } else if (type === 2) {
      audioBytes += len;
    }
  }
});

setInterval(() => {
  console.log(`fps: ${frames} | áudio: ${audioBytes} bytes/s`);
  frames = 0;
  audioBytes = 0;
}, 1000);

s.on('error', e => console.log('Erro:', e.message));
s.on('close', () => { console.log('Conexão fechada'); process.exit(); });