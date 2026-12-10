/**
 * SignalME server: links to Signal through signal-cli and serves the encrypted API
 * the SignalME MIDlet talks to (see j2me.js for the protocol).
 */

require('dotenv').config();

const KEY = process.env.J2ME_KEY || '';
if (!KEY) {
    console.error('Set J2ME_KEY in .env. Generate one with: node -e "console.log(require(\'./j2me\').newKey())"');
    process.exit(1);
}

const core = require('./signal');
const j2me = require('./j2me');

core.signal.start();
j2me.start(core, {
    key: KEY,
    host: process.env.J2ME_HOST || '127.0.0.1',
    port: parseInt(process.env.J2ME_PORT || '8083', 10),
    // persistent connection for the phone (SocketNet.java), 0 = off
    tcpPort: parseInt(process.env.J2ME_TCP_PORT || '8084', 10),
});

function shutdown() {
    core.saveNow();
    process.exit(0);
}
process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);
