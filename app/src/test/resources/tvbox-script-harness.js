const fs = require('fs');
const vm = require('vm');
const crypto = require('crypto');

const assets = process.argv[2];
if (!assets) throw new Error('assets directory missing');
const dir = assets + '/directory/';
const skulpt = assets + '/skulpt/';

function assert(condition, message) {
    if (!condition) throw new Error(message || 'assertion failed');
}

function baseContext() {
    const context = {
        console, setTimeout, clearTimeout, TextDecoder, Uint8Array, Uint32Array,
        DataView, Math, Array, String, Number, Object, RegExp, Promise, JSON,
        Error, Set, Map, Date, encodeURIComponent, decodeURIComponent,
        unescape, escape, URLSearchParams
    };
    context.globalThis = context;
    context.window = context;
    context.self = context;
    return vm.createContext(context);
}

function loadFiles(context, files) {
    for (const file of files) vm.runInContext(fs.readFileSync(file, 'utf8'), context);
}

async function runDirectory(context, options) {
    const args = {
        ...options.args,
        main: options.source,
        extra: options.extra || '',
        ext: JSON.stringify(options.ext || {}),
        kind: options.kind || 'JavaScript',
        key: options.key || 'site-key',
        local: options.local || {}
    };
    const seen = [];
    context.lgStart(args);
    for (let i = 0; i < 120; i++) {
        await new Promise(resolve => setTimeout(resolve, 0));
        const state = JSON.parse(context.lgState());
        if (state.state === 'get') {
            const method = state.method || 'GET';
            const key = JSON.stringify([method, state.url, state.headers || {}, state.body || '']);
            seen.push(state);
            let payload;
            if (options.reply) payload = options.reply(state, key);
            if (!payload) payload = options.replies[key];
            if (!payload) throw new Error('missing reply for ' + key);
            context.lgSupply(payload);
        } else if (state.state === 'done') {
            return { result: state.result, local: state.local || {}, seen };
        } else if (state.state !== 'wait') {
            throw new Error('script failed: ' + JSON.stringify(state));
        }
    }
    throw new Error('directory run timeout');
}

async function main() {
    // 1. Built-in crypto modules.
    const cryptoContext = baseContext();
    loadFiles(cryptoContext, [dir + 'Selectors.js', dir + 'Modules.js']);
    const lg = cryptoContext.lgCrypto;
    for (const value of ['', 'abc', '流光影院 123']) {
        for (const algorithm of ['md5', 'sha1', 'sha256']) {
            const expected = crypto.createHash(algorithm).update(value, 'utf8').digest('hex');
            assert(lg[algorithm + 'Hex'](value) === expected, algorithm + ' mismatch for ' + value);
        }
    }
    const C = cryptoContext.lgModules['crypto-js'];
    const key = C.enc.Utf8.parse('0123456789abcdef');
    const iv = C.enc.Utf8.parse('abcdef0123456789');
    const encrypted = C.AES.encrypt('hello 世界 123', key, { iv, mode: C.mode.CBC, padding: C.pad.Pkcs7 }).toString();
    const cipher = crypto.createCipheriv('aes-128-cbc', Buffer.from('0123456789abcdef'), Buffer.from('abcdef0123456789'));
    const expectedCipher = Buffer.concat([cipher.update('hello 世界 123', 'utf8'), cipher.final()]).toString('base64');
    assert(encrypted === expectedCipher, 'AES ciphertext mismatch');
    const decrypted = C.AES.decrypt(encrypted, key, { iv, mode: C.mode.CBC, padding: C.pad.Pkcs7 }).toString(C.enc.Utf8);
    assert(decrypted === 'hello 世界 123', 'AES decrypt mismatch');
    const passphrase = C.AES.encrypt('secret', 'pass123');
    assert(C.AES.decrypt(passphrase.toString(), 'pass123').toString(C.enc.Utf8) === 'secret', 'AES passphrase mismatch');
    assert(C.Base64.stringify('abc') === 'YWJj', 'Base64 stringify mismatch');

    // 2. Directory.js CatVod JS class: POST, custom headers, local persistence, playerContent.
    const jsContext = baseContext();
    loadFiles(jsContext, [dir + 'Selectors.js', dir + 'Modules.js', dir + 'Rules.js', dir + 'Directory.js']);
    const spiderSource =
        "const Spider = require('catvod').Spider;\n" +
        "const cheerio = require('cheerio');\n" +
        "const CryptoJS = require('crypto-js');\n" +
        "class S extends Spider {\n" +
        "  async init(ext) { this.extend = ext; }\n" +
        "  async homeContent(f) {\n" +
        "    const r = await this.net.request('https://example.org/home', {headers:{'User-Agent':'UA','X-A':'1'}});\n" +
        "    const doc = cheerio.load(r.content);\n" +
        "    return {class:[{type_id:'1',type_name:'电影'}], list:[{vod_id:'1',vod_name:doc('h1').text(),vod_remarks:CryptoJS.MD5('abc').toString()}]};\n" +
        "  }\n" +
        "  async playerContent(flag, id, vip) {\n" +
        "    const r = await this.net.request('https://example.org/api', {method:'POST',headers:{'Content-Type':'application/json','X-Post':'yes'},body:JSON.stringify({id:id})});\n" +
        "    this.local.set('last', r.content);\n" +
        "    return {parse:0,url:r.content,header:{Referer:'https://example.org/'},danmaku:'https://e.org/d.xml',sub:'https://e.org/s.vtt'};\n" +
        "  }\n" +
        "}\nmodule.exports = S;\n";
    const jsReply = state => {
        if (state.url === 'https://example.org/home')
            return { code: 200, content: '<h1>你好</h1>', headers: { 'content-type': 'text/html' }, url: state.url };
        if (state.url === 'https://example.org/api')
            return { code: 201, content: 'https://cdn.example.org/v.m3u8', headers: {}, url: state.url };
        return null;
    };
    const home = await runDirectory(jsContext, { source: spiderSource, args: { op: 'home', page: 1, filters: {} }, reply: jsReply });
    const homeJson = JSON.parse(home.result);
    assert(homeJson.class[0].type_name === '电影', 'home class mismatch');
    assert(homeJson.list[0].vod_name === '你好', 'cheerio module mismatch');
    assert(homeJson.list[0].vod_remarks === '900150983cd24fb0d6963f7d28e17f72', 'CryptoJS MD5 mismatch');
    assert(home.seen[0].method === 'GET' && home.seen[0].headers['X-A'] === '1', 'GET headers missing');
    const played = await runDirectory(jsContext, { source: spiderSource, args: { op: 'player', flag: '线路一', id: '7', vip: ['qq'], page: 1, filters: {} }, reply: jsReply });
    const playerJson = JSON.parse(played.result);
    assert(playerJson.parse === 0 && playerJson.url === 'https://cdn.example.org/v.m3u8', 'playerContent result mismatch');
    assert(playerJson.header.Referer === 'https://example.org/', 'player header mismatch');
    assert(playerJson.danmaku === 'https://e.org/d.xml' && playerJson.sub === 'https://e.org/s.vtt', 'player extras mismatch');
    assert(played.seen[0].method === 'POST' && played.seen[0].headers['X-Post'] === 'yes', 'POST headers missing');
    assert(played.seen[0].body === '{"id":"7"}', 'POST body mismatch');
    assert(Object.values(played.local).includes('https://cdn.example.org/v.m3u8'), 'local snapshot missing');
    const localReader =
        "module.exports={homeContent:async function(){return {list:[{vod_id:'1',vod_name:this.local.get('last')||'none'}]};}};\n";
    const persisted = await runDirectory(jsContext, { source: localReader, args: { op: 'home', page: 1, filters: {} }, local: played.local });
    assert(JSON.parse(persisted.result).list[0].vod_name === 'https://cdn.example.org/v.m3u8', 'local persistence mismatch');

    // 3. Rules.js lazy/player and proxy.
    const ruleSource = "var rule = { host:'https://rules.example.org', lazy:'js:({parse:0,url:input})' };\n";
    const rulePlayed = await runDirectory(jsContext, { source: ruleSource, args: { op: 'player', flag: '正片', id: 'https://rules.example.org/play/1', page: 1, filters: {} } });
    const ruleJson = JSON.parse(rulePlayed.result);
    assert(ruleJson.parse === 0 && ruleJson.url === 'https://rules.example.org/play/1', 'lazy rule player mismatch');
    const proxyRule = "var rule = { host:'https://rules.example.org', proxy:function(params){ return [200,'video/mp4',[1,2,3]]; } };\n";
    const proxied = await runDirectory(jsContext, { source: proxyRule, args: { op: 'proxy', value: '', page: 1, filters: {}, params: { do:'x' } } });
    const proxyJson = JSON.parse(proxied.result);
    assert(proxyJson.status === 200 && proxyJson.contentType === 'video/mp4' && proxyJson.base64 === true, 'rule proxy mismatch');

    // 4. Python.js: requests.post, hashlib.sha256, urllib.parse.urljoin, playerContent.
    const pyContext = baseContext();
    loadFiles(pyContext, [
        skulpt + 'skulpt.min.js', skulpt + 'skulpt-stdlib.js',
        dir + 'Modules.js', dir + 'Python.js', dir + 'Directory.js'
    ]);
    const pythonSource =
        "import requests, hashlib, urllib.parse\n" +
        "class Spider:\n" +
        "    def init(self, extend=''): pass\n" +
        "    def homeContent(self, f):\n" +
        "        r = requests.post('https://py.example.org/api', data={'a':'1'}, headers={'X-Py':'yes'})\n" +
        "        name = hashlib.sha256(r.text).hexdigest() + '|' + urllib.parse.urljoin('https://py.example.org/dir/', 'file.mp4')\n" +
        "        return {'list':[{'vod_id':'1','vod_name':name}]}\n" +
        "    def playerContent(self, flag, id, vipFlags=None):\n" +
        "        return {'parse':0,'url':'https://cdn.example.org/' + id + '.m3u8'}\n";
    const pyReply = state => {
        if (state.url === 'https://py.example.org/api')
            return { code: 200, content: 'abc', headers: { 'content-type': 'text/plain' }, url: state.url };
        return null;
    };
    const pyHome = await runDirectory(pyContext, {
        source: pythonSource, kind: 'Python',
        args: { op: 'home', page: 1, filters: {}, nonces: [] }, reply: pyReply
    });
    const pyJson = JSON.parse(pyHome.result);
    const expectedName = crypto.createHash('sha256').update('abc').digest('hex') + '|https://py.example.org/dir/file.mp4';
    assert(pyJson.list[0].vod_name === expectedName, 'python home mismatch: ' + pyJson.list[0].vod_name);
    assert(pyHome.seen.length === 1 && pyHome.seen[0].method === 'POST', 'python POST method mismatch');
    assert(pyHome.seen[0].headers['X-Py'] === 'yes', 'python POST header mismatch');
    assert(pyHome.seen[0].body === 'a=1', 'python POST body mismatch: ' + pyHome.seen[0].body);
    const pyPlayed = await runDirectory(pyContext, {
        source: pythonSource, kind: 'Python',
        args: { op: 'player', flag: '正片', id: 'ep1', vip: [], page: 1, filters: {}, nonces: [] }, reply: pyReply
    });
    const pyPlayer = JSON.parse(pyPlayed.result);
    assert(pyPlayer.parse === 0 && pyPlayer.url === 'https://cdn.example.org/ep1.m3u8', 'python player mismatch');
    console.log('SCRIPT_ASSETS_OK');
}

main().catch(error => {
    console.error(error && error.stack || error);
    process.exit(1);
});
