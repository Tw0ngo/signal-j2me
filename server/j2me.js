/**
 * SignalME phone API: a compact, end-to-end encrypted protocol for a
 * MIDP 2.0 client (tested target: Motorola Razr V3xx) that can only do plain HTTP.
 *
 * Everything travels as one POST /j2me with a binary body:
 *
 *   request  = 0x01 | nonce(12) | ChaCha20(kReqEnc, nonce, pt) | tag(16)
 *              tag = HMAC-SHA256(kReqMac, 0x01 | nonce | ct)[0..16]
 *   response = 0x01 | nonce(12) | ChaCha20(kResEnc, nonce, pt) | tag(16)
 *              tag = HMAC-SHA256(kResMac, 0x01 | reqNonce | nonce | ct)[0..16]
 *
 * Keys come from J2ME_KEY (26 random base32 characters, typed on the phone once):
 *   master = SHA-256("signal-j2me-v1:" + key), kX = HMAC-SHA256(master, "req-enc" | ...)
 *
 * Request plaintext:  "<clientTimeMs>\n<cmd>\t<arg>\t<arg>..."
 * Response plaintext: "<status>\n<serverTimeMs>\n<body>"   status = ok | err\t<msg> | clock
 * Fields are tab-separated; `\`, tab and newline inside a field are escaped as \\, \t, \n.
 * Text is UTF-8 (already reduced to Latin-1 by phoneText, which old phones can show).
 * Binary data (images) travels base64-encoded inside a field.
 *
 * Replay protection: client time must be within ±10 min of server time and every
 * nonce is accepted once. A request with a wrong clock gets an authenticated "clock"
 * reply carrying the server time, so the phone can correct its offset and retry.
 */

const crypto = require('crypto');
const fs = require('fs');
const http = require('http');
const net = require('net');
const path = require('path');

let sharp = null;
try { sharp = require('sharp'); } catch { console.error('[j2me] sharp missing: no images'); }

const VERSION = 1;
const MAX_SKEW = 10 * 60 * 1000;
const POLL_WAIT = 20 * 1000;
const MAX_POLLS = 8;
const MAX_BODY = 32 * 1024;     // upload chunks are 12 KB raw = 16 KB base64
const PAGE = 15;                // messages per page
const PAGE_CHARS = 2500;        // text budget per page (heap on the phone is small)
const RING = 300;               // recent messages kept for poll
const MAX_UPLOAD = 3 * 1024 * 1024;
const CACHE_BYTES = 8 * 1024 * 1024;
const AVATAR_TTL = 6 * 3600 * 1000;
const SENT_KEEP = 300;          // own uploaded images kept for display
const IMG_MAX_BYTES = 12 * 1024;   // default cap for a scaled image sent to the phone
const DL_TTL = 15 * 60 * 1000;     // browser download links (dl) stay valid this long
const DL_MAX = 50;
const DL_SIZE = 1024;              // longest side of a downloaded photo
const DL_BYTES = 150 * 1024;       // size cap for the phone browser's download
const DL_RE = /^\/j2me\/f\/([a-z2-7]{16})\/[\w.-]{1,64}$/;

const B32_RE = /^[a-z2-7]{26}$/;
const PLACEHOLDER_RE = /^\[(Image|Sticker)\]$/;

function hmac(key, ...parts) {
    const h = crypto.createHmac('sha256', key);
    for (const p of parts) h.update(p);
    return h.digest();
}

function deriveKeys(code) {
    const master = crypto.createHash('sha256').update('signal-j2me-v1:' + code).digest();
    return {
        reqEnc: hmac(master, 'req-enc'),
        reqMac: hmac(master, 'req-mac'),
        resEnc: hmac(master, 'res-enc'),
        resMac: hmac(master, 'res-mac'),
    };
}

function chacha(key, nonce, data) {
    // Node's chacha20 IV = 32-bit little-endian block counter | 96-bit nonce
    const iv = Buffer.concat([Buffer.alloc(4), nonce]);
    const c = crypto.createCipheriv('chacha20', key, iv);
    return Buffer.concat([c.update(data), c.final()]);
}

function normalizeKey(raw) {
    return String(raw || '').toLowerCase().replace(/[^a-z0-9]/g, '');
}

function newKey() {
    const alphabet = 'abcdefghijklmnopqrstuvwxyz234567';
    const bytes = crypto.randomBytes(26);
    return Array.from(bytes, b => alphabet[b & 31]).join('');
}

function esc(s) {
    return String(s ?? '').replace(/\\/g, '\\\\').replace(/\t/g, '\\t').replace(/\n/g, '\\n');
}

function unesc(s) {
    return String(s).replace(/\\(.)/g, (_, c) => (c === 'n' ? '\n' : c === 't' ? '\t' : c));
}

function row(...fields) {
    return fields.map(esc).join('\t');
}

/** Small byte-bounded LRU for scaled images. */
class Lru {
    constructor(max) { this.max = max; this.size = 0; this.map = new Map(); }
    get(k) {
        const v = this.map.get(k);
        if (v) { this.map.delete(k); this.map.set(k, v); }
        return v;
    }
    set(k, v) {
        if (this.map.has(k)) { this.size -= this.map.get(k).length; this.map.delete(k); }
        this.map.set(k, v);
        this.size += v.length;
        for (const [key, val] of this.map) {
            if (this.size <= this.max) break;
            this.map.delete(key);
            this.size -= val.length;
        }
    }
}

/**
 * ctx: the server core (see signal.js).
 */
function start(ctx, opts) {
    const code = normalizeKey(opts.key);
    if (!B32_RE.test(code)) {
        console.error('[j2me] J2ME_KEY must be 26 characters a-z / 2-7. Example: ' + newKey());
        return;
    }
    const keys = deriveKeys(code);
    const bootId = crypto.randomBytes(4).toString('hex');
    const sentDir = path.join(ctx.DATA_DIR, 'j2me-sent');
    try { fs.mkdirSync(sentDir, { recursive: true, mode: 0o700 }); } catch {}

    // ---------- recent messages (arrival order) for long polling ----------
    const ring = [];
    let seq = 0;
    const waiters = new Set();
    ctx.events.on('stored', (chatId, msg) => {
        ring.push({ seq: ++seq, chatId, msg });
        if (ring.length > RING) ring.shift();
        for (const w of waiters) w();
    });

    // ---------- replay protection ----------
    const seen = new Map();   // nonce hex -> expiry
    setInterval(() => {
        const now = Date.now();
        for (const [n, exp] of seen) if (exp < now) seen.delete(n);
        for (const [id, u] of uploads) if (u.at < now - 15 * 60000) uploads.delete(id);
    }, 60000).unref();

    // ---------- crude brute force / abuse brake ----------
    let failures = 0;
    let lockedUntil = 0;
    setInterval(() => { failures = 0; }, 60000).unref();

    function isGroup(id) {
        return ctx.groupIds.has(id) || !(id.startsWith('+') || ctx.UUID_RE.test(id));
    }

    function who(chatId, m) {
        if (m.senderId === 'Me') return 'Me';
        return isGroup(chatId) ? ctx.displayName(m.senderId) : '';
    }

    // Attachments the phone can show: images and stickers. "idx:kind:w:h" joined by ","
    function showable(m) {
        const out = [];
        (m.a || []).forEach((a, i) => {
            if (a.st) out.push(`${i}:s:0:0`);
            else if (/^image\//.test(a.t) && sharp) out.push(`${i}:i:${a.w || 0}:${a.h || 0}`);
        });
        return out.join(',');
    }

    function text(m) {
        let body = ctx.phoneText(m.text);
        if (showable(m)) body = body.split('\n').filter(l => !PLACEHOLDER_RE.test(l)).join('\n');
        return (m.q ? `[Re ${ctx.displayName(m.q.a).substring(0, 10)}: ${m.q.t}]\n` : '') + body;
    }

    function chatById(c) {
        const id = ctx.longIds[c];
        if (!id) throw new Error('unknown chat');
        return id;
    }

    function unreadCount(id) {
        const last = ctx.state.lastRead[id] || 0;
        let n = 0;
        for (const m of ctx.store[id] || []) if (m.senderId !== 'Me' && m.timestamp > last) n++;
        return n;
    }

    // ---------- media ----------
    const cache = new Lru(CACHE_BYTES);
    const downloads = new Map();   // token -> { id, ts, idx, until }

    function b64(result) {
        const data = typeof result === 'string' ? result : result?.data;
        if (!data) throw new Error('no data');
        return Buffer.from(data, 'base64');
    }

    async function rawAttachment(chatId, a) {
        if (a.local) return fs.promises.readFile(path.join(sentDir, a.local + '.jpg'));
        if (a.st) return b64(await ctx.signal.call('getSticker', { packId: a.st[0], stickerId: a.st[1] }));
        const tries = isGroup(chatId)
            ? [{ id: a.id, groupId: chatId }]
            : [{ id: a.id, recipient: chatId }];
        if (ctx.ACCOUNT) tries.push({ id: a.id, recipient: ctx.ACCOUNT });
        let err;
        for (const p of tries) {
            try { return b64(await ctx.signal.call('getAttachment', p)); } catch (e) { err = e; }
        }
        throw err;
    }

    // JPEG (baseline, no progressive: old decoders) fitting into w x h, transparency on white.
    // Quality, then size, goes down until the result fits maxBytes (the phone's heap is tiny).
    async function scale(buf, w, h, cover, maxBytes, background = '#ffffff') {
        const limit = maxBytes || IMG_MAX_BYTES;
        let out;
        for (let size = 1; size >= 0.5; size -= 0.25) {
            const W = Math.max(16, Math.round(w * size)), H = Math.max(16, Math.round(h * size));
            for (const quality of [72, 55, 40, 28]) {
                out = await sharp(buf, { failOn: 'none', animated: false })
                    .rotate()
                    .resize({ width: W, height: H, fit: cover ? 'cover' : 'inside', withoutEnlargement: !cover })
                    .flatten({ background })
                    .jpeg({ quality, progressive: false, chromaSubsampling: '4:2:0' })
                    .toBuffer();
                if (out.length <= limit) return out;
            }
        }
        return out;
    }

    // ---------- avatars ----------
    const avatars = new Map();   // chatId -> { hash, buf, at }   hash '' = none
    const avatarQueue = [];
    let avatarBusy = false;

    async function loadAvatar(id) {
        const tries = isGroup(id) ? [{ groupId: id }] : [{ contact: id }, { profile: id }];
        for (const p of tries) {
            try {
                const buf = b64(await ctx.signal.call('getAvatar', p));
                return { hash: crypto.createHash('sha256').update(buf).digest('hex').slice(0, 8), buf, at: Date.now() };
            } catch {}
        }
        return { hash: '', buf: null, at: Date.now() };
    }

    let avatarRun = Promise.resolve();
    function queueAvatars(ids) {
        for (const id of ids) {
            const a = avatars.get(id);
            if ((!a || a.at < Date.now() - AVATAR_TTL) && !avatarQueue.includes(id)) avatarQueue.push(id);
        }
        if (avatarBusy) return avatarRun;
        avatarBusy = true;
        avatarRun = (async () => {
            while (avatarQueue.length) {
                const id = avatarQueue.shift();
                avatars.set(id, await loadAvatar(id));
            }
            avatarBusy = false;
        })().catch(() => { avatarBusy = false; });
        return avatarRun;
    }

    // ---------- uploads ----------
    const uploads = new Map();   // id -> { chunks, size, at }

    function pruneSent() {
        fs.promises.readdir(sentDir).then(files => {
            files.sort();
            for (const f of files.slice(0, Math.max(0, files.length - SENT_KEEP))) {
                fs.promises.unlink(path.join(sentDir, f)).catch(() => {});
            }
        }).catch(() => {});
    }

    // ---------- commands ----------
    const commands = {
        hello() {
            return [row(bootId, seq, sharp ? 1 : 0)];
        },

        // rows: c, unread count, last ts, name, preview, avatar hash ('' = none / not known yet)
        async chats(args) {
            const page = Math.max(0, parseInt(args[0] || '0', 10) || 0);
            const per = 25;
            const all = ctx.chatList();
            const items = all.slice(page * per, (page + 1) * per);
            // the first list after a restart: give the avatars a moment, so they show right away
            await Promise.race([queueAvatars(items.map(c => c.id)), new Promise(r => setTimeout(r, 1500))]);
            const out = items.map(c => {
                const msgs = ctx.store[c.id];
                const last = msgs[msgs.length - 1];
                let preview = text(last).replace(/\s+/g, ' ').trim();
                if (!preview && showable(last)) preview = showable(last).includes(':s:') ? 'Sticker' : 'Foto';
                const prefix = last.senderId === 'Me' ? 'You: '
                    : isGroup(c.id) ? ctx.displayName(last.senderId).split(' ')[0] + ': ' : '';
                return row(ctx.shortId(c.id), unreadCount(c.id), last.timestamp,
                    ctx.displayName(c.id), (prefix + preview).substring(0, 48), avatars.get(c.id)?.hash || '');
            });
            out.unshift(row(all.length > (page + 1) * per ? 1 : 0));
            return out;
        },

        // msgs <c> <beforeTs|0>: header (name, group, hasOlder), then messages oldest first:
        // ts, who, text, attachments
        msgs(args) {
            const id = chatById(args[0]);
            const before = Number(args[1]) || Infinity;
            const msgs = ctx.store[id] || [];
            let end = msgs.length;
            while (end > 0 && msgs[end - 1].timestamp >= before) end--;
            const picked = [];
            let chars = 0;
            for (let i = end - 1; i >= 0 && picked.length < PAGE; i--) {
                const t = text(msgs[i]);
                if (picked.length && chars + t.length > PAGE_CHARS) break;
                chars += t.length;
                picked.unshift(msgs[i]);
            }
            if (before === Infinity && msgs.length) {
                ctx.state.lastRead[id] = Math.max(ctx.state.lastRead[id] || 0, msgs[msgs.length - 1].timestamp);
                ctx.scheduleSave();
            }
            const older = end - picked.length > 0 ? 1 : 0;
            return [row(ctx.displayName(id), isGroup(id) ? 1 : 0, older),
                ...picked.map(m => row(m.timestamp, who(id, m), text(m), showable(m)))];
        },

        mark(args) {
            const id = chatById(args[0]);
            const msgs = ctx.store[id] || [];
            if (msgs.length) {
                ctx.state.lastRead[id] = Math.max(ctx.state.lastRead[id] || 0, msgs[msgs.length - 1].timestamp);
                ctx.scheduleSave();
            }
            return [];
        },

        // poll <bootId> <sinceSeq> <wait 0|1>: c, ts, chat name, who, text, attachments
        async poll(args, res) {
            const since = Number(args[1]) || 0;
            const fresh = () => (args[0] !== bootId ? ring : ring.filter(r => r.seq > since));
            if (args[2] === '1' && !fresh().length && waiters.size < MAX_POLLS) {
                await new Promise(resolve => {
                    let timer;
                    const done = () => { clearTimeout(timer); waiters.delete(done); resolve(); };
                    timer = setTimeout(done, POLL_WAIT);
                    waiters.add(done);
                    res.on('close', done);
                });
            }
            const items = fresh().slice(-20);
            return [row(bootId, seq),
                ...items.map(r => row(ctx.shortId(r.chatId), r.msg.timestamp, ctx.displayName(r.chatId),
                    who(r.chatId, r.msg), text(r.msg).substring(0, 300), showable(r.msg)))];
        },

        async send(args) {
            const id = chatById(args[0]);
            const msg = String(args[1] || '').trim();
            if (!msg) throw new Error('empty message');
            if (msg.length > 2000) throw new Error('message too long');
            const params = isGroup(id) ? { groupId: id, message: msg } : { recipient: [id], message: msg };
            const result = await ctx.signal.call('send', params);
            const ts = result?.timestamp || Date.now();
            ctx.storeMessage(id, 'Me', msg, ts);
            return [row(ts)];
        },

        find(args) {
            const q = ctx.fold(args[0] || '');
            const c = ctx.contacts;
            return Object.keys(c)
                .filter(id => !q || ctx.fold(c[id]).includes(q) || ctx.plain(c[id]).includes(q) || id.toLowerCase().includes(q))
                .sort((x, y) => c[x].localeCompare(c[y], 'de', { sensitivity: 'base' }))
                .slice(0, 40)
                .map(id => row(ctx.shortId(id), c[id]));
        },

        // img <c> <ts> <idx> <maxW> <maxH> [maxBytes]: base64 JPEG, width, height
        async img(args) {
            if (!sharp) throw new Error('no images');
            const id = chatById(args[0]);
            const ts = Number(args[1]);
            const idx = parseInt(args[2], 10) || 0;
            const w = Math.min(1024, Math.max(16, parseInt(args[3], 10) || 96));
            const h = Math.min(1024, Math.max(16, parseInt(args[4], 10) || 96));
            const m = (ctx.store[id] || []).find(x => x.timestamp === ts);
            const a = m?.a?.[idx];
            if (!a) throw new Error('image gone');
            const maxBytes = Math.min(80000, Math.max(2000, parseInt(args[5], 10) || IMG_MAX_BYTES));
            const key = `${id}|${ts}|${idx}|${w}x${h}|${maxBytes}`;
            let out = cache.get(key);
            if (!out) {
                // stickers have no bubble: put them on the chat background color of the app
                out = await scale(await rawAttachment(id, a), w, h, false, maxBytes, a.st ? '#e6ebf1' : '#ffffff');
                cache.set(key, out);
            }
            const meta = await sharp(out).metadata();
            return [row(out.toString('base64'), meta.width, meta.height)];
        },

        // dl <c> <ts> <idx>: path (relative to the API URL) where the phone's browser can
        // fetch the photo as a plain JPEG and save it. Valid for DL_TTL, no key needed.
        async dl(args) {
            if (!sharp) throw new Error('no images');
            const id = chatById(args[0]);
            const ts = Number(args[1]);
            const idx = parseInt(args[2], 10) || 0;
            const m = (ctx.store[id] || []).find(x => x.timestamp === ts);
            if (!m?.a?.[idx]) throw new Error('image gone');
            const now = Date.now();
            for (const [t, d] of downloads) if (d.until < now) downloads.delete(t);
            if (downloads.size >= DL_MAX) downloads.delete(downloads.keys().next().value);
            const token = newKey().slice(0, 16);
            downloads.set(token, { id, ts, idx, until: now + DL_TTL });
            const d = new Date(ts), two = n => String(n).padStart(2, '0');
            const name = `signal_${d.getFullYear()}${two(d.getMonth() + 1)}${two(d.getDate())}`
                + `_${two(d.getHours())}${two(d.getMinutes())}${two(d.getSeconds())}.jpg`;
            return [row(`f/${token}/${name}`)];
        },

        // avatar <c> <size>: base64 JPEG (square) or nothing
        async avatar(args) {
            if (!sharp) return [];
            const id = chatById(args[0]);
            const size = Math.min(96, Math.max(16, parseInt(args[1], 10) || 32));
            let a = avatars.get(id);
            if (!a) { a = await loadAvatar(id); avatars.set(id, a); }
            if (!a.buf) return [];
            const key = `av|${id}|${a.hash}|${size}`;
            let out = cache.get(key);
            if (!out) {
                out = await scale(a.buf, size, size, true, 4096);
                cache.set(key, out);
            }
            return [row(out.toString('base64'), a.hash)];
        },

        // upbeg -> upload id; upput <id> <base64>; upsend <c> <id> <caption>
        upbeg() {
            if (uploads.size >= 3) throw new Error('too many uploads');
            const uid = crypto.randomBytes(6).toString('hex');
            uploads.set(uid, { chunks: [], size: 0, at: Date.now() });
            return [row(uid)];
        },

        upput(args) {
            const u = uploads.get(args[0]);
            if (!u) throw new Error('upload expired');
            const buf = Buffer.from(args[1] || '', 'base64');
            u.size += buf.length;
            if (u.size > MAX_UPLOAD) { uploads.delete(args[0]); throw new Error('image too large'); }
            u.chunks.push(buf);
            u.at = Date.now();
            return [row(u.size)];
        },

        async upsend(args) {
            if (!sharp) throw new Error('no images');
            const id = chatById(args[0]);
            const u = uploads.get(args[1]);
            if (!u) throw new Error('upload expired');
            uploads.delete(args[1]);
            const caption = String(args[2] || '').trim().substring(0, 2000);
            // re-encode: checks it really is an image, strips metadata, bounds the size
            const img = await sharp(Buffer.concat(u.chunks), { failOn: 'none' })
                .rotate()
                .resize({ width: 1600, height: 1600, fit: 'inside', withoutEnlargement: true })
                .jpeg({ quality: 85 })
                .toBuffer({ resolveWithObject: true });
            const att = `data:image/jpeg;filename=foto.jpg;base64,${img.data.toString('base64')}`;
            const params = isGroup(id)
                ? { groupId: id, message: caption, attachments: [att] }
                : { recipient: [id], message: caption, attachments: [att] };
            const result = await ctx.signal.call('send', params, 120000);
            const ts = result?.timestamp || Date.now();
            const local = `${ts}-${crypto.randomBytes(3).toString('hex')}`;
            await fs.promises.writeFile(path.join(sentDir, local + '.jpg'), img.data, { mode: 0o600 });
            pruneSent();
            ctx.storeMessage(id, 'Me', (caption ? caption + '\n' : '') + '[Image]', ts, undefined,
                [{ local, t: 'image/jpeg', w: img.info.width, h: img.info.height }]);
            return [row(ts)];
        },
    };

    // ---------- framing ----------
    function seal(reqNonce, plaintext) {
        const nonce = crypto.randomBytes(12);
        const ct = chacha(keys.resEnc, nonce, Buffer.from(plaintext, 'utf8'));
        const head = Buffer.from([VERSION]);
        const tag = hmac(keys.resMac, head, reqNonce, nonce, ct).subarray(0, 16);
        return Buffer.concat([head, nonce, ct, tag]);
    }

    function open(body) {
        if (body.length < 1 + 12 + 16 || body[0] !== VERSION) return null;
        const nonce = body.subarray(1, 13);
        const ct = body.subarray(13, body.length - 16);
        const tag = body.subarray(body.length - 16);
        const want = hmac(keys.reqMac, body.subarray(0, 1), nonce, ct).subarray(0, 16);
        if (!crypto.timingSafeEqual(tag, want)) return null;
        return { nonce, pt: chacha(keys.reqEnc, nonce, ct).toString('utf8') };
    }

    const QUIET = /unknown chat|empty message|too long|too large|expired|image gone|too many/;

    // One request body in, { status, buf } out; `conn` emits 'close' when the client goes away.
    async function handle(conn, body) {
        const send = (status, buf) => ({ status, buf });
        if (Date.now() < lockedUntil) return send(429, Buffer.alloc(0));
        const msg = open(body);
        if (!msg) {
            if (++failures > 30) lockedUntil = Date.now() + 60000;
            return send(403, Buffer.alloc(0));
        }
        const nl = msg.pt.indexOf('\n');
        const clientTime = Number(msg.pt.slice(0, nl));
        const [cmd, ...args] = msg.pt.slice(nl + 1).split('\t').map(unesc);
        const now = Date.now();
        const reply = (status, lines = []) =>
            send(200, seal(msg.nonce, [status, String(Date.now()), ...lines].join('\n')));

        if (!(Math.abs(now - clientTime) <= MAX_SKEW)) return reply('clock');
        const n = msg.nonce.toString('hex');
        if (seen.has(n)) return reply(row('err', 'replay'));
        seen.set(n, now + 2 * MAX_SKEW + 60000);

        const fn = Object.prototype.hasOwnProperty.call(commands, cmd) ? commands[cmd] : null;
        if (!fn) return reply(row('err', 'unknown command'));
        try {
            return reply('ok', await fn(args, conn));
        } catch (e) {
            if (!QUIET.test(e.message || '')) console.error('[j2me]', cmd, e.message);
            return reply(row('err', e.message || 'failed'));
        }
    }

    // GET /j2me/f/<token>/<name>.jpg: a photo for the phone's browser (see the dl command).
    // The browser saves into the phone's picture folder, which an unsigned MIDlet may not.
    async function download(req, res) {
        const t = DL_RE.exec(req.url.split('?')[0]);
        const d = t && downloads.get(t[1]);
        if (!d || d.until < Date.now()) {
            res.writeHead(404, { 'Content-Type': 'text/plain' });
            return res.end('Link expired\n');
        }
        const a = (ctx.store[d.id] || []).find(x => x.timestamp === d.ts)?.a?.[d.idx];
        if (!a) { res.writeHead(404); return res.end(); }
        const key = `dl|${d.id}|${d.ts}|${d.idx}`;
        let out = cache.get(key);
        if (!out) {
            out = await scale(await rawAttachment(d.id, a), DL_SIZE, DL_SIZE, false, DL_BYTES,
                a.st ? '#e6ebf1' : '#ffffff');
            cache.set(key, out);
        }
        res.writeHead(200, {
            'Content-Type': 'image/jpeg',
            'Content-Length': out.length,
            'Cache-Control': 'private, max-age=900',
        });
        res.end(req.method === 'HEAD' ? undefined : out);
    }

    const server = http.createServer((req, res) => {
        if ((req.method === 'GET' || req.method === 'HEAD') && req.url.startsWith('/j2me/f/')) {
            return download(req, res).catch(e => {
                console.error('[j2me] download', e.message);
                if (!res.headersSent) { res.writeHead(500); res.end(); }
            });
        }
        if (req.method !== 'POST' || req.url.split('?')[0] !== '/j2me') {
            res.writeHead(404, { 'Content-Type': 'text/plain' });
            return res.end('not found\n');
        }
        const chunks = [];
        let size = 0;
        req.on('data', c => {
            size += c.length;
            if (size > MAX_BODY) { res.writeHead(413); res.end(); req.destroy(); return; }
            chunks.push(c);
        });
        req.on('end', () => {
            if (size > MAX_BODY) return;
            handle(res, Buffer.concat(chunks)).then(({ status, buf }) => {
                res.writeHead(status, {
                    'Content-Type': 'application/octet-stream',
                    'Content-Length': buf.length,
                    'Cache-Control': 'no-store',
                });
                res.end(buf);
            }).catch(e => {
                console.error('[j2me]', e.message);
                if (!res.headersSent) { res.writeHead(500); res.end(); }
            });
        });
    });
    server.requestTimeout = 150000;
    server.headersTimeout = 15000;

    const listen = () => server.listen(opts.port, opts.host);
    server.on('listening', () => console.log(`[j2me] API on http://${opts.host}:${opts.port}/j2me`));
    server.on('error', e => {
        // The Tailscale address may not exist yet right after boot.
        console.error(`[j2me] listen on ${opts.host}:${opts.port} failed (${e.code}), retrying in 15s`);
        setTimeout(listen, 15000);
    });
    listen();

    // ---------- persistent TCP connection (SocketNet.java) ----------
    // An unsigned MIDlet gets a permission prompt per Connector.open, so the phone keeps one
    // connection open. Client: "SME1", then len(4) | body per request (len 0 = ping);
    // server: len(4) | code(1) | body, code 0 ok, 1 = 403, 2 = 429, 3 = error.
    // Same encrypted bodies as over HTTP; requests on one connection are answered in order.
    const MAX_SOCKETS = 4;
    const CODES = { 200: 0, 403: 1, 429: 2 };
    const sockets = [];
    const frame = (code, buf) => {
        const h = Buffer.alloc(5);
        h.writeUInt32BE(buf.length, 0);
        h[4] = code;
        return Buffer.concat([h, buf]);
    };
    const tcp = net.createServer(sock => {
        // a phone that lost its network reconnects with a new socket: the oldest one goes
        sockets.push(sock);
        while (sockets.length > MAX_SOCKETS) sockets.shift().destroy();
        sock.on('close', () => { const i = sockets.indexOf(sock); if (i >= 0) sockets.splice(i, 1); });
        sock.on('error', () => {});
        sock.setNoDelay(true);
        sock.setKeepAlive(true, 60000);
        sock.setTimeout(15000);   // until the magic, later the idle limit
        sock.on('timeout', () => sock.destroy());
        let buf = Buffer.alloc(0);
        let hello = false;
        let busy = false;
        const pump = () => {
            if (busy || sock.destroyed) return;
            if (!hello) {
                if (buf.length < 4) return;
                if (buf.subarray(0, 4).toString('latin1') !== 'SME1') return sock.destroy();
                buf = buf.subarray(4);
                hello = true;
                sock.setTimeout(10 * 60000);   // phone pings every ~45 s
            }
            if (buf.length < 4) return;
            const len = buf.readUInt32BE(0);
            if (len > MAX_BODY) return sock.destroy();
            if (len === 0) {
                buf = buf.subarray(4);
                sock.write(frame(0, Buffer.alloc(0)));
                return pump();
            }
            if (buf.length < 4 + len) return;
            const body = buf.subarray(4, 4 + len);
            buf = buf.subarray(4 + len);
            busy = true;
            handle(sock, body).then(({ status, buf: out }) => {
                if (!sock.destroyed) sock.write(frame(CODES[status] ?? 3, out));
            }, e => {
                console.error('[j2me]', e.message);
                if (!sock.destroyed) sock.write(frame(3, Buffer.alloc(0)));
            }).finally(() => { busy = false; pump(); });
        };
        sock.on('data', d => {
            buf = Buffer.concat([buf, d]);
            if (buf.length > MAX_BODY + 8) return sock.destroy();
            pump();
        });
    });
    tcp.maxConnections = 16;
    const listenTcp = () => tcp.listen(opts.tcpPort, opts.host);
    tcp.on('listening', () => console.log(`[j2me] socket API on ${opts.host}:${opts.tcpPort}`));
    tcp.on('error', e => {
        console.error(`[j2me] socket listen on ${opts.host}:${opts.tcpPort} failed (${e.code}), retrying in 15s`);
        setTimeout(listenTcp, 15000);
    });
    if (opts.tcpPort) listenTcp();
}

module.exports = { start, newKey, deriveKeys, chacha, hmac, normalizeKey, esc, unesc };
