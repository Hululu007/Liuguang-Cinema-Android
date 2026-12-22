/* Built-in compatible modules for CatVod/drpy JS directories:
 * crypto-js (MD5/SHA1/SHA256/AES/Base64/Hex), uri, gbk, htmlparser2. */
(() => {
    const B64 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
    function utf8Bytes(value) {
        const s = String(value == null ? '' : value), out = [];
        for (let i = 0; i < s.length; i++) {
            let c = s.charCodeAt(i);
            if (c >= 0xd800 && c <= 0xdbff && i + 1 < s.length) {
                const d = s.charCodeAt(i + 1);
                if (d >= 0xdc00 && d <= 0xdfff) { c = 0x10000 + ((c - 0xd800) << 10) + (d - 0xdc00); i++; }
            }
            if (c < 0x80) out.push(c);
            else if (c < 0x800) out.push(0xc0 | c >> 6, 0x80 | c & 63);
            else if (c < 0x10000) out.push(0xe0 | c >> 12, 0x80 | c >> 6 & 63, 0x80 | c & 63);
            else out.push(0xf0 | c >> 18, 0x80 | c >> 12 & 63, 0x80 | c >> 6 & 63, 0x80 | c & 63);
        }
        return out;
    }
    function utf8String(bytes) {
        let out = '';
        for (let i = 0; i < bytes.length;) {
            const c = bytes[i++] & 255;
            if (c < 0x80) out += String.fromCharCode(c);
            else if (c < 0xe0) out += String.fromCharCode(((c & 31) << 6) | (bytes[i++] & 63));
            else if (c < 0xf0) out += String.fromCharCode(((c & 15) << 12) | ((bytes[i++] & 63) << 6) | (bytes[i++] & 63));
            else {
                const n = ((c & 7) << 18) | ((bytes[i++] & 63) << 12) | ((bytes[i++] & 63) << 6) | (bytes[i++] & 63);
                out += String.fromCodePoint(n);
            }
        }
        return out;
    }
    function toBytes(value) {
        if (value == null) return [];
        if (typeof value === 'string') return utf8Bytes(value);
        if (value instanceof Uint8Array) return Array.from(value);
        if (Array.isArray(value)) return value.map(x => typeof x === 'string' ? x.charCodeAt(0) & 255 : Number(x) & 255);
        if (value.bytes) return Array.from(value.bytes);
        return utf8Bytes(String(value));
    }
    function b64Encode(bytes) {
        let bits = 0, value = 0, out = '';
        for (const b of bytes) {
            value = (value << 8) | (b & 255); bits += 8;
            while (bits >= 6) { bits -= 6; out += B64[(value >> bits) & 63]; }
        }
        if (bits) out += B64[(value << (6 - bits)) & 63];
        return out.padEnd(Math.ceil(out.length / 4) * 4, '=');
    }
    function b64Decode(text) {
        const out = [];
        let bits = 0, value = 0;
        for (const ch of String(text || '')) {
            const n = B64.indexOf(ch);
            if (n < 0) continue;
            value = (value << 6) | n; bits += 6;
            if (bits >= 8) { bits -= 8; out.push((value >> bits) & 255); }
        }
        return out;
    }
    function hex(bytes) { return bytes.map(b => (b & 255).toString(16).padStart(2, '0')).join(''); }
    function unhex(text) {
        const s = String(text || '').replace(/[^0-9a-f]/gi, ''), out = [];
        for (let i = 0; i + 1 < s.length; i += 2) out.push(parseInt(s.slice(i, i + 2), 16));
        return out;
    }
    function rotl32(x, n) { return ((x << n) | (x >>> (32 - n))) >>> 0; }
    function add32(a, b) { return (a + b) >>> 0; }
    function md5(input) {
        const bytes = toBytes(input);
        if (bytes.length > 1048576) throw { kind: 'method' };
        const len = bytes.length;
        const total = ((len + 72) & ~63);
        const data = new Uint8Array(total);
        data.set(bytes);
        data[len] = 128;
        const view = new DataView(data.buffer);
        view.setUint32(total - 8, (len * 8) >>> 0, true);
        view.setUint32(total - 4, Math.floor(len / 0x20000000), true);
        const s = [7, 12, 17, 22, 5, 9, 14, 20, 4, 11, 16, 23, 6, 10, 15, 21];
        const k = [];
        for (let i = 0; i < 64; i++) k[i] = Math.floor(Math.abs(Math.sin(i + 1)) * 4294967296) >>> 0;
        let state = new Uint32Array([0x67452301, 0xefcdab89, 0x98badcfe, 0x10325476]);
        for (let p = 0; p < data.length; p += 64) {
            let [a, b, c, d] = state;
            for (let i = 0; i < 64; i++) {
                const f = i < 16 ? ((b & c) | (~b & d)) : i < 32 ? ((d & b) | (~d & c)) :
                    i < 48 ? (b ^ c ^ d) : (c ^ (b | ~d));
                const g = (i < 16 ? i : i < 32 ? 5 * i + 1 : i < 48 ? 3 * i + 5 : 7 * i) & 15;
                const n = s[(i >> 4) * 4 + (i & 3)];
                const v = (a + f + k[i] + view.getUint32(p + g * 4, true)) >>> 0;
                [a, b, c, d] = [d, (b + rotl32(v, n)) >>> 0, b, c];
            }
            state[0] = (state[0] + a) >>> 0; state[1] = (state[1] + b) >>> 0;
            state[2] = (state[2] + c) >>> 0; state[3] = (state[3] + d) >>> 0;
        }
        const out = [];
        state.forEach(v => { out.push(v & 255, v >> 8 & 255, v >> 16 & 255, v >> 24 & 255); });
        return out;
    }
    function sha1(input) {
        const bytes = toBytes(input);
        const len = bytes.length;
        const total = ((len + 72) & ~63);
        const data = new Uint8Array(total);
        data.set(bytes); data[len] = 128;
        const view = new DataView(data.buffer);
        const bits = len * 8;
        view.setUint32(total - 8, Math.floor(bits / 0x100000000), false);
        view.setUint32(total - 4, bits >>> 0, false);
        let h0 = 0x67452301, h1 = 0xefcdab89, h2 = 0x98badcfe, h3 = 0x10325476, h4 = 0xc3d2e1f0;
        const w = new Uint32Array(80);
        for (let p = 0; p < data.length; p += 64) {
            for (let i = 0; i < 16; i++) w[i] = view.getUint32(p + i * 4, false);
            for (let i = 16; i < 80; i++) w[i] = rotl32(w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16], 1);
            let a = h0, b = h1, c = h2, d = h3, e = h4;
            for (let i = 0; i < 80; i++) {
                let f, k;
                if (i < 20) { f = (b & c) | (~b & d); k = 0x5a827999; }
                else if (i < 40) { f = b ^ c ^ d; k = 0x6ed9eba1; }
                else if (i < 60) { f = (b & c) | (b & d) | (c & d); k = 0x8f1bbcdc; }
                else { f = b ^ c ^ d; k = 0xca62c1d6; }
                const t = (rotl32(a, 5) + f + e + k + w[i]) >>> 0;
                e = d; d = c; c = rotl32(b, 30); b = a; a = t;
            }
            h0 = (h0 + a) >>> 0; h1 = (h1 + b) >>> 0; h2 = (h2 + c) >>> 0;
            h3 = (h3 + d) >>> 0; h4 = (h4 + e) >>> 0;
        }
        const out = [];
        for (const h of [h0, h1, h2, h3, h4]) out.push(h >>> 24 & 255, h >>> 16 & 255, h >>> 8 & 255, h & 255);
        return out;
    }
    function sha256(input) {
        const bytes = toBytes(input);
        const len = bytes.length;
        const total = ((len + 72) & ~63);
        const data = new Uint8Array(total);
        data.set(bytes); data[len] = 128;
        const view = new DataView(data.buffer);
        const bits = len * 8;
        view.setUint32(total - 8, Math.floor(bits / 0x100000000), false);
        view.setUint32(total - 4, bits >>> 0, false);
        const K = [
            0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
            0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
            0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
            0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
            0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
            0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
            0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
            0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2
        ];
        const h = [0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19];
        const w = new Uint32Array(64);
        const rotr = (x, n) => ((x >>> n) | (x << (32 - n))) >>> 0;
        for (let p = 0; p < data.length; p += 64) {
            for (let i = 0; i < 16; i++) w[i] = view.getUint32(p + i * 4, false);
            for (let i = 16; i < 64; i++) {
                const s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >>> 3);
                const s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >>> 10);
                w[i] = (w[i - 16] + s0 + w[i - 7] + s1) >>> 0;
            }
            let [a, b, c, d, e, f, g, k] = h;
            for (let i = 0; i < 64; i++) {
                const S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
                const ch = (e & f) ^ (~e & g);
                const t1 = (k + S1 + ch + K[i] + w[i]) >>> 0;
                const S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
                const maj = (a & b) ^ (a & c) ^ (b & c);
                const t2 = (S0 + maj) >>> 0;
                k = g; g = f; f = e; e = (d + t1) >>> 0; d = c; c = b; b = a; a = (t1 + t2) >>> 0;
            }
            h[0] = (h[0] + a) >>> 0; h[1] = (h[1] + b) >>> 0; h[2] = (h[2] + c) >>> 0; h[3] = (h[3] + d) >>> 0;
            h[4] = (h[4] + e) >>> 0; h[5] = (h[5] + f) >>> 0; h[6] = (h[6] + g) >>> 0; h[7] = (h[7] + k) >>> 0;
        }
        const out = [];
        for (const v of h) out.push(v >>> 24 & 255, v >>> 16 & 255, v >>> 8 & 255, v & 255);
        return out;
    }
    // AES implementation (128/192/256-bit, CBC + PKCS7).
    function gmul(a, b) {
        let p = 0;
        for (let i = 0; i < 8; i++) {
            if (b & 1) p ^= a;
            const hi = a & 0x80;
            a = (a << 1) & 255;
            if (hi) a ^= 0x1b;
            b >>= 1;
        }
        return p & 255;
    }
    function rotl8(x, n) { return ((x << n) | (x >>> (8 - n))) & 255; }
    const SBOX = new Uint8Array(256), INV = new Uint8Array(256);
    {
        let p = 1, q = 1;
        do {
            p = p ^ ((p << 1) & 255) ^ (p & 0x80 ? 0x1b : 0);
            q ^= q << 1; q ^= q << 2; q ^= q << 4; q &= 255;
            if (q & 0x80) q ^= 0x09;
            const x = q ^ rotl8(q, 1) ^ rotl8(q, 2) ^ rotl8(q, 3) ^ rotl8(q, 4) ^ 0x63;
            SBOX[p] = x; INV[x] = p;
        } while (p !== 1);
        SBOX[0] = 0x63; INV[0x63] = 0;
    }
    function expandKey(key) {
        const nk = key.length / 4, nr = nk + 6, w = new Uint32Array(4 * (nr + 1));
        for (let i = 0; i < nk; i++) w[i] = (key[i * 4] << 24 | key[i * 4 + 1] << 16 | key[i * 4 + 2] << 8 | key[i * 4 + 3]) >>> 0;
        const rcon = [0x01,0x02,0x04,0x08,0x10,0x20,0x40,0x80,0x1b,0x36];
        for (let i = nk; i < w.length; i++) {
            let t = w[i - 1];
            if (i % nk === 0) {
                t = ((SBOX[t >>> 16 & 255] << 24) | (SBOX[t >>> 8 & 255] << 16) | (SBOX[t & 255] << 8) | SBOX[t >>> 24 & 255]) >>> 0;
                t = (t ^ (rcon[i / nk - 1] << 24)) >>> 0;
            } else if (nk > 6 && i % nk === 4) {
                t = ((SBOX[t >>> 24 & 255] << 24) | (SBOX[t >>> 16 & 255] << 16) | (SBOX[t >>> 8 & 255] << 8) | SBOX[t & 255]) >>> 0;
            }
            w[i] = (w[i - nk] ^ t) >>> 0;
        }
        return { nr, w };
    }
    function addKey(s, w, round) {
        for (let c = 0; c < 4; c++) {
            const k = w[round * 4 + c];
            s[c * 4] ^= k >>> 24 & 255; s[c * 4 + 1] ^= k >>> 16 & 255;
            s[c * 4 + 2] ^= k >>> 8 & 255; s[c * 4 + 3] ^= k & 255;
        }
    }
    function encryptBlock(input, key) {
        const s = input.slice(), { nr, w } = key;
        addKey(s, w, 0);
        for (let r = 1; r <= nr; r++) {
            for (let i = 0; i < 16; i++) s[i] = SBOX[s[i]];
            // ShiftRows (column-major state)
            const t = s.slice();
            for (let c = 0; c < 4; c++) for (let row = 1; row < 4; row++)
                s[c * 4 + row] = t[((c + row) % 4) * 4 + row];
            if (r < nr) {
                for (let c = 0; c < 4; c++) {
                    const a = s[c * 4], b = s[c * 4 + 1], cc = s[c * 4 + 2], d = s[c * 4 + 3];
                    s[c * 4] = gmul(a, 2) ^ gmul(b, 3) ^ cc ^ d;
                    s[c * 4 + 1] = a ^ gmul(b, 2) ^ gmul(cc, 3) ^ d;
                    s[c * 4 + 2] = a ^ b ^ gmul(cc, 2) ^ gmul(d, 3);
                    s[c * 4 + 3] = gmul(a, 3) ^ b ^ cc ^ gmul(d, 2);
                }
            }
            addKey(s, w, r);
        }
        return s;
    }
    function decryptBlock(input, key) {
        const s = input.slice(), { nr, w } = key;
        addKey(s, w, nr);
        for (let r = nr - 1; r >= 0; r--) {
            const t = s.slice();
            for (let c = 0; c < 4; c++) for (let row = 1; row < 4; row++)
                s[((c + row) % 4) * 4 + row] = t[c * 4 + row];
            for (let i = 0; i < 16; i++) s[i] = INV[s[i]];
            addKey(s, w, r);
            if (r > 0) {
                for (let c = 0; c < 4; c++) {
                    const a = s[c * 4], b = s[c * 4 + 1], cc = s[c * 4 + 2], d = s[c * 4 + 3];
                    s[c * 4] = gmul(a, 14) ^ gmul(b, 11) ^ gmul(cc, 13) ^ gmul(d, 9);
                    s[c * 4 + 1] = gmul(a, 9) ^ gmul(b, 14) ^ gmul(cc, 11) ^ gmul(d, 13);
                    s[c * 4 + 2] = gmul(a, 13) ^ gmul(b, 9) ^ gmul(cc, 14) ^ gmul(d, 11);
                    s[c * 4 + 3] = gmul(a, 11) ^ gmul(b, 13) ^ gmul(cc, 9) ^ gmul(d, 14);
                }
            }
        }
        return s;
    }
    function keyBytes(key) {
        if (key && key.bytes) return key.bytes.slice();
        if (Array.isArray(key)) return key.map(x => x & 255);
        if (key instanceof Uint8Array) return Array.from(key);
        return utf8Bytes(String(key || ''));
    }
    function deriveKey(passphrase, salt) {
        let out = [];
        let block = null;
        const pass = utf8Bytes(passphrase);
        while (out.length < 48) {
            const input = block ? block.concat(salt) : pass.concat(salt);
            block = md5(input);
            out = out.concat(block);
        }
        return out.slice(0, 48);
    }
    class WordArray {
        constructor(bytes) { this.bytes = bytes.map(b => b & 255); this.sigBytes = this.bytes.length; }
        toString(encoder) {
            if (encoder === Enc.Utf8) return utf8String(this.bytes);
            if (encoder === Enc.Hex) return hex(this.bytes);
            if (encoder === Enc.Base64) return b64Encode(this.bytes);
            return hex(this.bytes);
        }
        concat(other) { return new WordArray(this.bytes.concat(other.bytes || toBytes(other))); }
        clone() { return new WordArray(this.bytes.slice()); }
    }
    const Enc = {
        Utf8: { stringify: w => utf8String(w.bytes), parse: s => new WordArray(utf8Bytes(s)) },
        Base64: { stringify: w => b64Encode(w.bytes), parse: s => new WordArray(b64Decode(s)) },
        Hex: { stringify: w => hex(w.bytes), parse: s => new WordArray(unhex(s)) }
    };
    function normalKey(key) {
        if (key instanceof WordArray) return key.bytes;
        if (key && key.bytes) return key.bytes;
        if (typeof key === 'string') return utf8Bytes(key);
        if (Array.isArray(key) || key instanceof Uint8Array) return Array.from(key);
        return utf8Bytes(String(key || ''));
    }
    function pkcs7(bytes) {
        const n = 16 - (bytes.length % 16);
        return bytes.concat(new Array(n).fill(n));
    }
    function unpad(bytes) {
        if (!bytes.length) return bytes;
        const n = bytes[bytes.length - 1];
        if (n < 1 || n > 16 || n > bytes.length) return bytes;
        for (let i = bytes.length - n; i < bytes.length; i++) if (bytes[i] !== n) return bytes;
        return bytes.slice(0, bytes.length - n);
    }
    const Config = { mode: { CBC: 'CBC', ECB: 'ECB' }, pad: { Pkcs7: 'Pkcs7', NoPadding: 'NoPadding' } };
    const AES = {
        encrypt(message, key, cfg = {}) {
            const plain = message instanceof WordArray ? message.bytes : toBytes(message);
            let actualKey, iv, prefix = [];
            const rawKey = key instanceof WordArray ? key.bytes : (typeof key === 'string' || Array.isArray(key) || key instanceof Uint8Array ? normalKey(key) : null);
            if (key instanceof WordArray || Array.isArray(key) || key instanceof Uint8Array || rawKey && (rawKey.length === 16 || rawKey.length === 24 || rawKey.length === 32)) {
                actualKey = rawKey;
            } else {
                const salt = [];
                for (let i = 0; i < 8; i++) salt.push(Math.floor(Math.random() * 256));
                const derived = deriveKey(key, salt);
                actualKey = derived.slice(0, 32).slice(0, derived.length >= 32 ? 32 : 16);
                if (actualKey.length !== 16 && actualKey.length !== 24 && actualKey.length !== 32) actualKey = actualKey.slice(0, 16);
                iv = derived.slice(32, 48);
                prefix = utf8Bytes('Salted__').concat(salt);
            }
            const cipherKey = expandKey(actualKey);
            const ivBytes = cfg.iv ? normalKey(cfg.iv) : (iv || new Array(16).fill(0));
            const pad = (cfg.padding || cfg.pad) === Config.pad.NoPadding ? plain : pkcs7(plain);
            const out = [];
            let prev = ivBytes.slice(0, 16);
            while (prev.length < 16) prev.push(0);
            for (let i = 0; i < pad.length; i += 16) {
                const block = pad.slice(i, i + 16);
                for (let j = 0; j < 16; j++) block[j] ^= prev[j];
                prev = encryptBlock(block, cipherKey);
                out.push(...prev);
            }
            const ciphertext = new WordArray(prefix.concat(out));
            const params = {
                ciphertext,
                toString(encoder) { return encoder ? encoder.stringify(ciphertext) : b64Encode(ciphertext.bytes); }
            };
            return params;
        },
        decrypt(ciphertext, key, cfg = {}) {
            let bytes = ciphertext instanceof WordArray ? ciphertext.bytes : typeof ciphertext === 'string' ? b64Decode(ciphertext) : toBytes(ciphertext);
            let actualKey, iv = cfg.iv ? normalKey(cfg.iv) : null;
            const rawKey = key instanceof WordArray ? key.bytes : (key && key.bytes ? key.bytes : normalKey(key));
            if (key instanceof WordArray || key && key.bytes || Array.isArray(key) || key instanceof Uint8Array) actualKey = rawKey;
            else if (rawKey.length === 16 || rawKey.length === 24 || rawKey.length === 32) actualKey = rawKey;
            else {
                if (bytes.length < 16 || utf8String(bytes.slice(0, 8)) !== 'Salted__') return new WordArray([]);
                const salt = bytes.slice(8, 16);
                const derived = deriveKey(key, salt);
                actualKey = derived.slice(0, 32); iv = derived.slice(32, 48);
                bytes = bytes.slice(16);
            }
            if (!iv) iv = new Array(16).fill(0);
            if (actualKey.length !== 16 && actualKey.length !== 24 && actualKey.length !== 32) actualKey = actualKey.slice(0, 16);
            const cipherKey = expandKey(actualKey);
            const out = [];
            let prev = iv.slice(0, 16);
            while (prev.length < 16) prev.push(0);
            for (let i = 0; i + 15 < bytes.length; i += 16) {
                const block = bytes.slice(i, i + 16);
                const plain = decryptBlock(block, cipherKey);
                for (let j = 0; j < 16; j++) plain[j] ^= prev[j];
                out.push(...plain);
                prev = block;
            }
            const unpadded = (cfg.padding || cfg.pad) === Config.pad.NoPadding ? out : unpad(out);
            return new WordArray(unpadded);
        }
    };
    class WordArrayEncoder { static stringify(w) { return w.toString(); } static parse(v) { return new WordArray(String(v)); } }
    const CryptoJS = {
        MD5: input => new WordArray(md5(input)),
        SHA1: input => new WordArray(sha1(input)),
        SHA256: input => new WordArray(sha256(input)),
        AES, enc: Enc, lib: { WordArray }, mode: Config.mode, pad: Config.pad,
        Base64: { stringify: s => b64Encode(toBytes(s)), parse: s => utf8String(b64Decode(s)) },
        WordArray: { create: bytes => new WordArray(bytes || []) }
    };
    function digestHex(fn, input) { return hex(fn(input)); }
    // URI helper.
    function Uri(address) {
        if (!(this instanceof Uri)) return new Uri(address);
        const value = String(address || '');
        const m = /^([a-z][\w+.-]*):\/\/([^/?#]*)([^?#]*)(\?[^#]*)?(#.*)?$/i.exec(value);
        this.href = value;
        this.protocol = m ? m[1] + ':' : '';
        this.hostname = m ? String(m[2]).replace(/^.*@/, '').replace(/:\d+$/, '') : '';
        this.host = this.hostname;
        this.port = m && /:(\d+)$/.test(String(m[2])) ? RegExp.$1 : '';
        this.pathname = m ? m[3] || '/' : '';
        this.search = m ? m[4] || '' : '';
        this.hash = m ? m[5] || '' : '';
        this.path = this.pathname + this.search;
    }
    Uri.prototype.toString = function () { return this.href; };
    Uri.prototype.host_ = function () { return this.hostname; };
    Uri.prototype.addQuery = function (key, value) { return this.href + (this.href.includes('?') ? '&' : '?') + encodeURIComponent(key) + '=' + encodeURIComponent(value); };
    function uriModule(address) { return new Uri(address); }
    uriModule.URI = Uri;
    uriModule.Uri = Uri;
    uriModule.uri = Uri;
    uriModule.URL = Uri;
    uriModule.default = uriModule;
    function gbkHost(op, value) {
        if (globalThis.lgHostGbk !== true || typeof globalThis.lgHostGbkCall !== 'function') return null;
        try {
            const result = globalThis.lgHostGbkCall(op, value);
            return typeof result === 'string' ? result : null;
        } catch (error) {
            // A pending host request suspends the guest by throwing kind 'gbk'.
            // Propagate it so Directory.js can report the replay state.
            if (error && error.kind === 'gbk') throw error;
            return null;
        }
    }
    function gbkDecode(input) {
        const bytes = toBytes(input);
        const decoded = gbkHost('decode', b64Encode(bytes));
        if (decoded !== null) return decoded;
        try {
            if (typeof TextDecoder !== 'undefined') return new TextDecoder('gbk').decode(new Uint8Array(bytes));
        } catch (_) { /* fall through */ }
        return utf8String(bytes);
    }
    function gbkEncode(text) {
        const value = String(text);
        const encoded = gbkHost('encode', value);
        if (encoded !== null) return b64Decode(encoded);
        return utf8Bytes(value);
    }
    const gbk = { decode: gbkDecode, decodeURI: gbkDecode, encode: gbkEncode };
    function htmlparser2() {
        const sel = globalThis.lgSelectors || {};
        function nodeText(node) { return sel.text ? sel.text(node) : String(node && node.attrs && node.attrs.text || ''); }
        return {
            parseDocument(html) { return sel.tree ? sel.tree(html) : { tag: '', attrs: {}, children: [], html: String(html || '') }; },
            parseDOM(html) { return this.parseDocument(html); },
            DomUtils: {
                findAll(test, nodes) {
                    const list = Array.isArray(nodes) ? nodes : [nodes], out = [];
                    const visit = n => { if (!n) return; if (!test || test(n)) out.push(n); for (const c of n.children || []) visit(c); };
                    list.forEach(visit); return out;
                },
                findOne(test, nodes) { return this.findAll(test, nodes)[0] || null; },
                getText: nodeText,
                textContent: nodeText,
                getAttribute: (name, node) => node && node.attrs ? node.attrs[String(name).toLowerCase()] : undefined
            }
        };
    }
    globalThis.lgCrypto = {
        md5Hex: input => digestHex(md5, input),
        sha1Hex: input => digestHex(sha1, input),
        sha256Hex: input => digestHex(sha256, input),
        md5: input => hex(md5(input)),
        sha1: input => hex(sha1(input)),
        sha256: input => hex(sha256(input)),
        b64Encode, b64Decode, hex, unhex, toBytes,
        AES, CryptoJS
    };
    globalThis.lgModules = {
        'crypto-js': CryptoJS, 'crypto.js': CryptoJS, 'cryptojs': CryptoJS, 'CryptoJS': CryptoJS,
        'uri': uriModule,
        'gbk': { default: gbk, gbk, GBK: gbk, ...gbk },
        'htmlparser2': htmlparser2()
    };
})();
''
