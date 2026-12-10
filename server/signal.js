/**
 * SignalME server core: one long-running `signal-cli jsonRpc` process (talked to over
 * stdin/stdout, no JVM start per request), the message store, contacts and text helpers.
 * j2me.js builds the phone API on top of what this module exports.
 */

const { spawn } = require('child_process');
const readline = require('readline');
const EventEmitter = require('events');
const fs = require('fs');
const path = require('path');

const ACCOUNT = process.env.SIGNAL_ACCOUNT || '';
const SIGNAL_CLI = process.env.SIGNAL_CLI || 'signal-cli';
const SIGNAL_CONFIG = process.env.SIGNAL_CONFIG || '';
const DATA_DIR = process.env.DATA_DIR || __dirname;
const MAX_MESSAGES = parseInt(process.env.MAX_MESSAGES || '50', 10);

const MSG_STORE_FILE = path.join(DATA_DIR, 'messages_store.json');
const STATE_FILE = path.join(DATA_DIR, 'state.json');

// ==================== Persistence ====================

function loadJson(file, fallback) {
    try { return JSON.parse(fs.readFileSync(file, 'utf8')); } catch { return fallback; }
}

function saveJson(file, data) {
    const tmp = file + '.tmp';
    fs.writeFileSync(tmp, JSON.stringify(data), { mode: 0o600 });
    fs.renameSync(tmp, file);
}

// messages_store.json keeps the original format: { chatId: [{senderId, text, timestamp}] }
const store = loadJson(MSG_STORE_FILE, {});
const state = Object.assign(
    { shortIds: {}, nextShortId: 1, lastRead: {}, names: {} },
    loadJson(STATE_FILE, {})
);
const longIds = {};
// Lets j2me.js see every newly stored message.
const events = new EventEmitter();
for (const [id, s] of Object.entries(state.shortIds)) longIds[s] = id;

let saveTimer = null;
function scheduleSave() {
    if (saveTimer) return;
    saveTimer = setTimeout(() => {
        saveTimer = null;
        try {
            saveJson(MSG_STORE_FILE, store);
            saveJson(STATE_FILE, state);
        } catch (e) {
            console.error('[Store] save failed:', e.message);
        }
    }, 1000);
}

// Signal ids are 36-44 chars; a short number keeps requests to the phone small.
function shortId(id) {
    if (!state.shortIds[id]) {
        const s = String(state.nextShortId++);
        state.shortIds[id] = s;
        longIds[s] = id;
        scheduleSave();
    }
    return state.shortIds[id];
}

// ==================== Contacts ====================

// id -> display name. Persisted so names are there right after a restart.
const contacts = state.names;
const uuidToNumber = {};  // uuid -> phone number
const groupIds = new Set();

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

// One chat per person, whether signal-cli reports their number or their uuid.
function canonical(id) {
    if (!id) return id;
    return uuidToNumber[id] || id;
}

function displayName(id) {
    if (!id) return 'Unknown';
    if (id === 'Me') return 'Me';
    const n = contacts[id] || contacts[canonical(id)];
    if (n) return n;
    if (id.startsWith('+')) return id;
    return id.substring(0, 6) + '..';
}

// Messages that arrived before the contact list was loaded may sit under a uuid.
function mergeAliases() {
    for (const [uuid, number] of Object.entries(uuidToNumber)) {
        if (store[uuid]) {
            for (const m of store[uuid]) {
                storeMessage(number, m.senderId === uuid ? number : m.senderId, m.text, m.timestamp, m.q, m.a);
            }
            delete store[uuid];
            state.lastRead[number] = Math.max(state.lastRead[number] || 0, state.lastRead[uuid] || 0);
            delete state.lastRead[uuid];
        }
        if (state.shortIds[uuid] && !state.shortIds[number]) {
            state.shortIds[number] = state.shortIds[uuid];
        }
        if (state.shortIds[uuid]) {
            longIds[state.shortIds[uuid]] = number;
            delete state.shortIds[uuid];
        }
        for (const list of Object.values(store)) {
            for (const m of list) {
                if (m.senderId === uuid) m.senderId = number;
                if (m.q?.a === uuid) m.q.a = number;
            }
        }
    }
    scheduleSave();
}

function nameOf(c) {
    const join = (...p) => p.filter(Boolean).join(' ').trim();
    return c.nickName
        || join(c.nickGivenName, c.nickFamilyName)
        || c.name
        || join(c.givenName, c.familyName)
        || join(c.profile?.givenName, c.profile?.familyName)
        || c.profileName
        || c.username
        || '';
}

async function refreshContacts() {
    try {
        // allRecipients also lists people who are not in the address book
        // (group members, message requests), so they get a name too.
        const list = await signal.call('listContacts', { allRecipients: true })
            .catch(() => signal.call('listContacts', {}));
        if (Array.isArray(list)) {
            for (const c of list) {
                const uuid = c.uuid || c.aci;
                if (uuid && c.number) uuidToNumber[uuid] = c.number;
                const name = phoneText(nameOf(c));
                const id = c.number || uuid;
                if (id && name) contacts[id] = name;
            }
        }
        mergeAliases();
        scheduleSave();
    } catch (e) {
        console.error('[Contacts]', e.message || e);
    }
    try {
        const groups = await signal.call('listGroups', {});
        if (Array.isArray(groups)) {
            for (const g of groups) {
                if (!g.id) continue;
                groupIds.add(g.id);
                contacts[g.id] = '#' + phoneText(g.name || 'Group');
            }
        }
    } catch (e) {
        console.error('[Groups]', e.message || e);
    }
}

// ==================== Text helpers ====================

// Characters outside ISO-8859-1 that have a sensible stand-in.
const CHAR_MAP = {
    '€': 'EUR', '„': '"', '“': '"', '”': '"', '‘': "'", '’': "'", '‚': "'",
    '–': '-', '—': '-', '…': '...', '•': '*',
    '😂': ':D', '🤣': ':D', '😀': ':D', '😃': ':D', '😄': ':D', '😁': ':D',
    '🙂': ':)', '😊': ':)', '☺': ':)', '😉': ';)', '😢': ":'(", '😭': ":'(",
    '🙁': ':(', '☹': ':(', '😛': ':P', '😜': ';P', '😮': ':O', '😘': ':*',
    '❤': '<3', '♥': '<3', '👍': '(y)', '👎': '(n)', '🙏': '(pray)',
};
const CHAR_RE = new RegExp(Object.keys(CHAR_MAP).join('|'), 'gu');
const LATIN1_RE = /^[\x20-\x7E\xA0-\xFF\n]$/;

// Old phones show ISO-8859-1 (umlauts, ß, é, ...). Everything else is mapped,
// stripped of its accent (č -> c) or replaced with '?'.
function phoneText(text) {
    if (text == null) return '';
    const out = [];
    for (const ch of String(text)
        .replace(/[︎️‍]/g, '')
        .replace(CHAR_RE, c => CHAR_MAP[c])
        .replace(/\r\n?/g, '\n')
        .replace(/\t/g, ' ')
        .normalize('NFC')) {
        if (LATIN1_RE.test(ch)) { out.push(ch); continue; }
        const base = ch.normalize('NFD').replace(/[̀-ͯ]/g, '');
        out.push(base && [...base].every(c => LATIN1_RE.test(c)) ? base : '?');
    }
    return out.join('').replace(/\?{2,}/g, '?').trim();
}

function plain(text) {
    return phoneText(text).toLowerCase().normalize('NFD').replace(/[\u0300-\u036f]/g, '').replace(/ß/g, 'ss');
}

// For search: "mueller", "müller" and "muller" all find Müller.
function fold(text) {
    return phoneText(text).toLowerCase()
        .replace(/ä/g, 'ae').replace(/ö/g, 'oe').replace(/ü/g, 'ue').replace(/ß/g, 'ss')
        .normalize('NFD').replace(/[̀-ͯ]/g, '');
}


// ==================== Message store ====================

function storeMessage(chatId, senderId, text, timestamp, quote, att) {
    if (!chatId || !text || !String(text).trim()) return;
    const list = store[chatId] || (store[chatId] = []);
    if (list.some(m => m.timestamp === timestamp && m.text === text)) return;
    const msg = { senderId: senderId || 'Unknown', text, timestamp };
    if (quote) msg.q = quote;
    if (att && att.length) msg.a = att;
    list.push(msg);
    list.sort((a, b) => a.timestamp - b.timestamp);
    if (list.length > MAX_MESSAGES) list.splice(0, list.length - MAX_MESSAGES);
    shortId(chatId);
    scheduleSave();
    events.emit('stored', chatId, msg);
}

function quoteOf(dm) {
    if (!dm.quote) return undefined;
    return {
        a: canonical(dm.quote.authorNumber || dm.quote.authorUuid || dm.quote.author),
        t: phoneText(dm.quote.text || '').substring(0, 20),
    };
}

function describe(dm) {
    let text = '';
    if (dm.message) text += dm.message;
    if (dm.sticker) text += (text ? '\n' : '') + '[Sticker]';
    for (const a of dm.attachments || []) {
        const type = (a.contentType || '').split('/')[0];
        const label = { image: 'Image', video: 'Video', audio: 'Voice' }[type] || 'File';
        text += (text ? '\n' : '') + `[${label}]`;
    }
    return text;
}

// Attachment references for the J2ME client (images and stickers can be shown there).
function attsOf(dm) {
    const out = [];
    for (const a of dm.attachments || []) {
        if (a.id) out.push({ id: a.id, t: a.contentType || '', w: a.width || 0, h: a.height || 0 });
    }
    const st = dm.sticker;
    if (st && st.packId != null && st.stickerId != null) out.push({ st: [st.packId, st.stickerId], t: 'sticker' });
    return out;
}

function handleEnvelope(env) {
    if (!env) return;
    const source = canonical(env.sourceNumber || env.sourceUuid || env.source) || 'Unknown';
    const ts = env.timestamp || Date.now();

    // Every message carries the sender's profile name; use it for people
    // signal-cli has no contact entry for yet.
    if (env.sourceUuid && env.sourceNumber) uuidToNumber[env.sourceUuid] = env.sourceNumber;
    const profileName = phoneText(env.sourceName || '');
    if (source !== 'Unknown' && profileName && !contacts[source]) {
        contacts[source] = profileName;
        scheduleSave();
    }

    const dm = env.dataMessage || env.editMessage?.dataMessage;
    if (dm && !dm.reaction && !dm.remoteDelete) {
        const text = describe(dm);
        const chat = dm.groupInfo?.groupId || source;
        if (text) storeMessage(chat, source, (env.editMessage ? '(edited) ' : '') + text, ts, quoteOf(dm), attsOf(dm));
    }

    const sent = env.syncMessage?.sentMessage;
    if (sent && !sent.reaction && !sent.remoteDelete) {
        const text = describe(sent);
        const chat = sent.groupInfo?.groupId
            || canonical(sent.destinationNumber || sent.destinationUuid || sent.destination);
        if (text && chat) storeMessage(chat, 'Me', text, sent.timestamp || ts, quoteOf(sent), attsOf(sent));
    }
}

// ==================== signal-cli JSON-RPC ====================

class SignalRpc extends EventEmitter {
    constructor() {
        super();
        this.nextId = 1;
        this.pending = new Map();
        this.proc = null;
    }

    start() {
        const args = [];
        if (SIGNAL_CONFIG) args.push('--config', SIGNAL_CONFIG);
        if (ACCOUNT) args.push('-a', ACCOUNT);
        args.push('jsonRpc');

        console.log('[signal-cli] starting:', SIGNAL_CLI, args.join(' '));
        const proc = spawn(SIGNAL_CLI, args, { stdio: ['pipe', 'pipe', 'pipe'] });
        this.proc = proc;

        readline.createInterface({ input: proc.stdout }).on('line', line => this.onLine(line));
        readline.createInterface({ input: proc.stderr }).on('line', line => console.error('[signal-cli]', line));

        proc.on('error', e => console.error('[signal-cli] spawn failed:', e.message));
        proc.on('exit', code => {
            console.error(`[signal-cli] exited (${code}), restarting in 10s`);
            this.proc = null;
            for (const p of this.pending.values()) p.reject(new Error('signal-cli exited'));
            this.pending.clear();
            setTimeout(() => this.start(), 10000);
        });
        this.emit('start');
    }

    onLine(line) {
        let msg;
        try { msg = JSON.parse(line); } catch { return; }
        if (msg.id != null && this.pending.has(msg.id)) {
            const p = this.pending.get(msg.id);
            this.pending.delete(msg.id);
            if (msg.error) p.reject(new Error(msg.error.message || 'signal-cli error'));
            else p.resolve(msg.result);
        } else if (msg.method === 'receive') {
            const params = msg.params || {};
            this.emit('envelope', params.envelope || params.result?.envelope);
        }
    }

    call(method, params, timeoutMs = 60000) {
        return new Promise((resolve, reject) => {
            if (!this.proc) return reject(new Error('signal-cli not running'));
            const id = this.nextId++;
            const timer = setTimeout(() => {
                this.pending.delete(id);
                reject(new Error(`${method} timed out`));
            }, timeoutMs);
            this.pending.set(id, {
                resolve: v => { clearTimeout(timer); resolve(v); },
                reject: e => { clearTimeout(timer); reject(e); },
            });
            this.proc.stdin.write(JSON.stringify({ jsonrpc: '2.0', method, params, id }) + '\n');
        });
    }
}

const signal = new SignalRpc();
signal.on('envelope', env => {
    try { handleEnvelope(env); } catch (e) { console.error('[receive]', e.message); }
});
signal.on('start', () => setTimeout(refreshContacts, 3000));
setInterval(refreshContacts, 10 * 60 * 1000);

// ==================== Chat list ====================

// Chats with at least one message, newest first.
function chatList() {
    return Object.keys(store)
        .filter(id => store[id].length)
        .map(id => {
            const last = store[id][store[id].length - 1];
            return { id, ts: last.timestamp, unread: last.senderId !== 'Me' && last.timestamp > (state.lastRead[id] || 0) };
        })
        .sort((x, y) => y.ts - x.ts);
}

function saveNow() {
    try { saveJson(MSG_STORE_FILE, store); saveJson(STATE_FILE, state); } catch (e) {
        console.error('[Store] save failed:', e.message);
    }
}

module.exports = {
    events, store, state, longIds, contacts, groupIds, UUID_RE, signal, uuidToNumber, DATA_DIR, ACCOUNT,
    shortId, displayName, phoneText, fold, plain, storeMessage, chatList, scheduleSave, saveNow,
};
