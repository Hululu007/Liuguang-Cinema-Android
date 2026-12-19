/* Executed only in an empty AndroidX JS isolate. A synchronous guest request suspends
 * the lookup by recording the missing input. Replaying the entry with the answer
 * memoized keeps the guest API synchronous without a Java object bridge. */
(() => {
    const replies = new Map(), localData = new Map();
    let state, job, missing;
    const fail = kind => { const error = new Error(kind); error.kind = kind; throw error; };
    const parse = s => typeof s === 'string' ? JSON.parse(s || '{}') : s || {};
    const alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
    function b64(binary) {
        let bits=0, value=0, out='';
        for (const c of String(binary)) {
            value=(value<<8)|(c.charCodeAt(0)&255); bits+=8;
            while (bits>=6) { bits-=6; out+=alphabet[(value>>bits)&63]; }
        }
        if (bits) out+=alphabet[(value<<(6-bits))&63];
        return out.padEnd(Math.ceil(out.length/4)*4,'=');
    }
    function decode(encoded) {
        let bits=0, value=0, out='';
        for (const c of String(encoded)) {
            const n=alphabet.indexOf(c);
            if (n<0) continue;
            value=(value<<6)|n; bits+=6;
            if (bits>=8) { bits-=8; out+=String.fromCharCode((value>>bits)&255); }
        }
        return out;
    }
    function hasHeader(headers, name) {
        return Object.keys(headers || {}).some(k => k.toLowerCase() === name);
    }
    function formEncode(data) {
        if (typeof data === 'string') return data;
        if (data == null) return '';
        const parts = [];
        if (Array.isArray(data)) {
            for (const pair of data) if (pair && pair.length >= 2)
                parts.push(encodeURIComponent(pair[0]) + '=' + encodeURIComponent(pair[1]));
        } else {
            for (const [k, v] of Object.entries(data))
                parts.push(encodeURIComponent(k) + '=' + encodeURIComponent(v == null ? '' : v));
        }
        return parts.join('&');
    }
    function optionsOf(options) {
        if (options == null) return { method: 'GET', headers: {}, body: null };
        if (typeof options === 'string') return { method: 'GET', headers: {}, body: null };
        const method = String(options.method || (options.body != null || options.data != null || options.json != null ? 'POST' : 'GET')).toUpperCase();
        let headers = options.headers || options.header || {};
        if (headers instanceof Map) headers = Object.fromEntries(headers);
        else headers = { ...headers };
        let body = options.body;
        if (body == null && options.json != null) {
            body = typeof options.json === 'string' ? options.json : JSON.stringify(options.json);
            if (!hasHeader(headers, 'content-type')) headers['Content-Type'] = 'application/json';
        }
        if (body == null && options.data != null) body = options.data;
        if (body != null && typeof body !== 'string') {
            if (body instanceof Uint8Array || body instanceof ArrayBuffer) {
                const bytes = body instanceof Uint8Array ? body : new Uint8Array(body);
                body = Array.from(bytes, b => String.fromCharCode(b)).join('');
            } else if (typeof body === 'object') {
                if (hasHeader(headers, 'content-type') && JSON.stringify(headers).toLowerCase().includes('application/json'))
                    body = JSON.stringify(body);
                else {
                    body = formEncode(body);
                    if (!hasHeader(headers, 'content-type')) headers['Content-Type'] = 'application/x-www-form-urlencoded';
                }
            } else body = String(body);
        }
        if (body != null) body = String(body);
        return { method, headers, body };
    }
    function enrich(raw, url) {
        const content = raw && raw.content != null ? String(raw.content) : '';
        const code = raw && raw.code != null ? Number(raw.code) : 200;
        const headers = raw && raw.headers ? raw.headers : {};
        const value = {
            content, text: content, body: content, code, status: code, statusCode: code,
            headers, url: raw && raw.url ? raw.url : url, ok: code >= 200 && code < 300
        };
        value.json = () => JSON.parse(content || '{}');
        value.textValue = () => content;
        return value;
    }
    function normalizeRequestUrl(raw) {
        let value = String(raw || '').trim();
        if (value.startsWith('//')) value = 'https:' + value;
        const m = /^(https?:\/\/[^/?#]+)(.*)$/i.exec(value);
        if (!m) return value.replace(/ /g, '%20');
        const rest = m[2].replace(/[ {}\[\]|"^`<>]/g, c => encodeURIComponent(c));
        return m[1] + rest;
    }
    function request(url, options={}) {
        const opt = optionsOf(options);
        if (!['GET','POST','PUT','HEAD','PATCH','DELETE'].includes(opt.method)) fail('method');
        url = normalizeRequestUrl(url);
        const headers = opt.headers || {};
        const key = JSON.stringify([opt.method, url, headers, opt.body || '']);
        if (replies.has(key)) return enrich(replies.get(key), url);
        if (!missing) missing = { url, headers, method: opt.method, body: opt.body || '', key };
        fail('get');
    }
    const body = (url, options) => request(url,options).content;
    const local = {
        get: (...args) => {
            const space = args.length > 1 ? args[0] : (job && job.key || '');
            const key = args.length > 1 ? args[1] : args[0];
            return localData.get(JSON.stringify([space,key])) || '';
        },
        set: (...args) => {
            const space = args.length > 2 ? args[0] : (job && job.key || '');
            const key = args.length > 2 ? args[1] : args[0];
            const value = args.length > 2 ? args[2] : args[1];
            localData.set(JSON.stringify([space,key]),String(value));
        },
        delete: (...args) => {
            const space = args.length > 1 ? args[0] : (job && job.key || '');
            const key = args.length > 1 ? args[1] : args[0];
            localData.delete(JSON.stringify([space,key]));
        },
        clear: space => {
            if (space == null) localData.clear();
            else for (const k of Array.from(localData.keys())) {
                try { if (JSON.parse(k)[0] === space) localData.delete(k); } catch (_) {}
            }
        }
    };
    class Spider {
        constructor() {
            this.siteKey = job.key;
            this.local = local;
            this.net = {
                get: (url,headers) => body(url,{headers}),
                post: (url,data,headers) => body(url,{method:'POST',data,headers}),
                request: (url,options) => request(url,options),
                fetch: (url,options) => body(url,options)
            };
        }
    }
    function context() {
        const empty = ()=>{};
        const modules = globalThis.lgModules || {};
        const cryptojs = modules['crypto-js'] || globalThis.lgCrypto?.CryptoJS;
        const selectors = globalThis.lgSelectors || {};
        const $js = {
            toString(fn) {
                if (typeof fn === 'function') {
                    const src = fn.toString().trim();
                    const stripped = src
                        .replace(/^(?:async\s*)?(?:\([^)]*\)|[A-Za-z_$][\w$]*)\s*=>\s*/, '')
                        .replace(/^function\s*[A-Za-z_$0-9]*\s*\([^)]*\)\s*/, '');
                    const unwrapped = stripped.startsWith('{') && stripped.endsWith('}')
                        ? stripped.slice(1, -1) : ('return ' + stripped);
                    return 'js:' + unwrapped;
                }
                return 'js:' + String(fn || '');
            }
        };
        const isPostOptions = v => v && typeof v === 'object' && !Array.isArray(v) &&
            ('body' in v || 'headers' in v || 'header' in v || 'method' in v || 'data' in v || 'json' in v);
        const env = {
            $js,
            req:request, request:body, fetch:body, http:request, local, Spider, log:empty, print:empty,
            post: (url, data, headers) => headers === undefined && isPostOptions(data)
                ? body(url, { method: 'POST', ...data })
                : body(url, { method: 'POST', data, headers }),
            postJson: (url, data, headers) => body(url,{method:'POST',json:data,headers}),
            get: (url, headers) => body(url,{headers}),
            console:{log:empty,info:empty,error:empty,debug:empty,warn:empty},
            atob:decode,btoa:b64,
            base64Encode:s=>b64(unescape(encodeURIComponent(s))),
            base64Decode:s=>decodeURIComponent(escape(decode(s))),
            md5: s => globalThis.lgCrypto ? globalThis.lgCrypto.md5(s) : '',
            md5X: s => globalThis.lgCrypto ? globalThis.lgCrypto.md5Hex(s) : '',
            stringify: JSON.stringify,
            encodeUrl: encodeURIComponent,
            decodeUrl: decodeURIComponent,
            urljoin2: selectors.urljoin,
            joinUrl: selectors.urljoin,
            getProxyUrl: () => 'proxy://',
            CryptoJS: cryptojs,
            MOBILE_UA:'Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/130.0 Mobile Safari/537.36',
            PC_UA:'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/130.0 Safari/537.36',
            UC_UA:'Mozilla/5.0 (Linux; U; Android 13; zh-CN; M2012K11AC Build/TKQ1) AppleWebKit/537.36 Chrome/100.0.4896.58 UCBrowser/16.0.0.0 Mobile Safari/537.36',
            IOS_UA:'Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 Version/17.0 Mobile/15E148 Safari/604.1',
            getItem:(k,d)=>local.get(job.key,k)||d, setItem:(k,v)=>local.set(job.key,k,v),
            page:(page,pagecount,limit,total,list)=>({page,pagecount,limit,total,list}),
            ...selectors,
            jsp:{pdfh:selectors.pdfh,pdfa:selectors.pdfa,pd:selectors.pd}
        };
        env.UA=env.MOBILE_UA;
        env.require=name=>{
            if (name==='catvod') return env;
            if (name==='cheerio') return { load:env.load, default:{ load:env.load } };
            if (modules[name]) return modules[name];
            if (name==='url') return { URL: modules.uri?.URI, URLSearchParams };
            fail('module');
        };
        return env;
    }
    function load(source,env) {
        const allowed = new Set(['catvod','cheerio','crypto-js','crypto.js','cryptojs','uri','gbk','htmlparser2','url']);
        const code=String(source||'').replace(/^\s*import\s+([^;]+?)\s+from\s+['"]([^'"]+)['"]\s*;?/gm,(_all,what,from)=>{
            if (!allowed.has(from)) fail('module');
            if (from==='catvod') return '';
            const target = JSON.stringify(from);
            const value = what.trim();
            if (/^\{/.test(value)) {
                const spec = value.replace(/^\{|\}$/g,'').split(',').map(x=>x.trim()).filter(Boolean)
                    .map(x=>x.includes(' as ')? x.replace(/\s+as\s+/g,':') : x).join(',');
                return 'const {'+spec+'}=require('+target+');';
            }
            if (value.startsWith('* as ') || value.startsWith('*')) {
                const name = value.replace(/^\*\s*(?:as\s+)?/,'') || 'module';
                return 'const '+name+'=require('+target+');';
            }
            return 'const '+value+'=require('+target+');';
        }).replace(/^\s*import\s+['"]([^'"]+)['"]\s*;?/gm,(_all,from)=>{
            if (!allowed.has(from)) fail('module');
            return from==='catvod' ? '' : 'require('+JSON.stringify(from)+');';
        }).replace(/\bexport\s+default\s+/g,'module.exports = ')
          .replace(/\bexport\s+(?=(?:async\s+)?(?:function|class|const|let|var)\s)/g,'');
        const module={exports:{}};
        const names=['init','home','homeVod','category','search','detail','homeContent','homeVideoContent',
            'categoryContent','searchContent','detailContent','playerContent','liveContent','proxyLocal',
            'proxy','action','destroy'];
        const expose=names.map(k=>k+':typeof '+k+'==="function"?'+k+':undefined').join(',');
        const scope={...env, module, exports:module.exports, require:env.require};
        const factory=new Function('__scope','with(__scope){'+code+'\n;'+
          'if(typeof __jsEvalReturn==="function")return __jsEvalReturn();'+
          'if(typeof __jsEvalReturn==="object")return __jsEvalReturn;'+
          'if(typeof rule==="object")return {__rule:rule};'+
          'if(typeof spider==="object")return spider;'+
          'if(typeof module.exports==="function"||Object.keys(module.exports).length)return module.exports;'+
          'return {'+expose+'};}');
        const value=factory(scope);
        // Direct rule functions close over this particular script scope.
        // Bind input and result slots there, without writing any VM globals.
        if (value?.__rule) return {__rule:value.__rule,bindings:scope};
        if (typeof value==='function') { try { return new value(); } catch (_) { return value; } }
        return value;
    }
    function normalizePlayer(value) {
        if (value == null) return {};
        if (typeof value === 'string') {
            const text = value.trim();
            if (text.startsWith('{') || text.startsWith('[')) return parse(text);
            if (text.startsWith('http://') || text.startsWith('https://') || text.startsWith('proxy://') || text.startsWith('rtsp://'))
                return { parse: 0, url: text };
            return { parse: 1, url: text };
        }
        return value;
    }
    function binaryToBase64(value) {
        if (value instanceof Uint8Array) return b64(Array.from(value, b => String.fromCharCode(b)).join(''));
        if (value instanceof ArrayBuffer) return b64(Array.from(new Uint8Array(value), b => String.fromCharCode(b)).join(''));
        if (Array.isArray(value)) return b64(value.map(x => String.fromCharCode(Number(x) & 255)).join(''));
        if (typeof value === 'string') return b64(unescape(encodeURIComponent(value)));
        return b64(unescape(encodeURIComponent(String(value))));
    }
    function proxyResult(result) {
        if (result == null) fail('missing');
        if (typeof result === 'string') {
            if (/^https?:\/\//i.test(result.trim()))
                return { status: 302, contentType: 'text/plain', headers: { Location: result.trim() }, body: '' };
            return { status: 200, contentType: 'text/plain; charset=utf-8', headers: {}, body: result, base64: false };
        }
        if (Array.isArray(result) && result.length > 0 && result.every(x => typeof x === 'number')) {
            return { status: 200, contentType: 'application/octet-stream', headers: {},
                body: binaryToBase64(result), base64: true };
        }
        if (Array.isArray(result)) {
            let status = 200, contentType = 'application/octet-stream', headers = {}, body = '', isBinary = false;
            result.forEach((item, index) => {
                if (item == null) return;
                if (typeof item === 'number') { if (index === 0 && item >= 200 && item <= 599) status = item; }
                else if (typeof item === 'string') {
                    if (/^[A-Za-z0-9.+-]+\/[A-Za-z0-9.+-]+/.test(item)) contentType = item;
                    else if (!body) body = item;
                } else if (item instanceof Uint8Array || item instanceof ArrayBuffer || Array.isArray(item)) {
                    body = binaryToBase64(item); isBinary = true;
                } else if (typeof item === 'object') headers = item;
            });
            return { status, contentType, headers, body, base64: isBinary };
        }
        if (typeof result === 'object') {
            if (result.status != null || result.contentType || result.body != null) return result;
            if (result.url) return { status: 302, contentType: 'text/plain', headers: { Location: result.url }, body: '' };
            return result;
        }
        return { status: 200, contentType: 'text/plain; charset=utf-8', headers: {}, body: String(result), base64: false };
    }
    async function runJs(q) {
        const env=context();
        let provider=await load(q.extra || q.main,env);
        if (provider?.__rule) {
            const result=await globalThis.lgRules(provider.__rule,q,env,fail,provider.bindings);
            if (q.op==='proxy') return proxyResult(result);
            if (q.op==='player') return normalizePlayer(result);
            return result;
        }
        if (!provider) fail('missing');
        if (typeof provider==='object') {
            if (!provider.local) provider.local=env.local;
            if (!provider.net) provider.net={get:(url,headers)=>body(url,{headers}),
                post:(url,data,headers)=>body(url,{method:'POST',data,headers}),
                request:(url,options)=>request(url,options),fetch:(url,options)=>body(url,options)};
            if (!provider.siteKey) provider.siteKey=q.key;
        }
        const cat=provider instanceof Spider || ['homeContent','categoryContent','searchContent','detailContent','homeVideoContent']
            .some(k=>typeof provider[k]==='function');
        const ext=typeof q.ext==='string'?q.ext:JSON.stringify(q.ext);
        if (provider.init) await provider.init(cat ? ext : {skey:q.key,stype:3,ext:q.ext,extend:q.ext});
        const call=async (legacy,modern,args,optional=false)=>{
            const f=provider[modern] || provider[legacy];
            if (typeof f!=='function') { if(optional)return {}; fail('missing'); }
            const value = await f.apply(provider,args);
            return parse(value);
        };
        switch (q.op) {
            case 'home': {
                const home=await call('home','homeContent',[true],true);
                if(!home.list?.length) {
                    const extra=await call('homeVod','homeVideoContent',[],true);
                    if (extra.list) home.list=extra.list;
                    else if (Array.isArray(extra)) home.list=extra;
                }
                if (!home.list && !home.class && !Array.isArray(home)) fail('missing');
                return home;
            }
            case 'category': return call('category','categoryContent',[q.value,cat?String(q.page):q.page,true,q.filters]);
            case 'search': return call('search','searchContent',[q.value,false,cat?String(q.page):q.page]);
            case 'detail': return call('detail','detailContent',[provider.detailContent?[q.value]:q.value]);
            case 'player': {
                const f=provider.playerContent || provider.play || provider.getPlay || provider.player;
                if (typeof f!=='function') {
                    if (q.value && /\.(?:m3u8|mp4|flv|mpd|mkv)(?:[?#]|$)/i.test(String(q.value)))
                        return { parse: 0, url: String(q.value) };
                    fail('missing');
                }
                const result=await f.call(provider,q.flag||'',q.id||q.value,q.vip||[]);
                return normalizePlayer(result);
            }
            case 'live': {
                const f=provider.liveContent || provider.live;
                if (typeof f!=='function') fail('missing');
                return await f.call(provider,q.url||q.value||q.ext||'');
            }
            case 'proxy': {
                const f=provider.proxyLocal || provider.proxy || provider.handleProxy;
                if (typeof f!=='function') fail('missing');
                const result=await f.call(provider,q.params||{});
                return proxyResult(result);
            }
            case 'action': {
                const f=provider.action;
                if (typeof f!=='function') fail('missing');
                return await f.call(provider,q.value||'');
            }
            default: fail('method');
        }
    }
    function execute() {
        missing=null;
        state={state:'wait'};
        const finish=(result,error)=>{
            const snapshot=Object.fromEntries(localData.entries());
            if (missing) { state={state:'get',url:missing.url,headers:missing.headers,method:missing.method,
                body:missing.body, local:snapshot}; return; }
            if (error) {
                // Never return script messages, stack traces, addresses or variable
                // names across the sandbox boundary.
                const fallback=error instanceof SyntaxError?'syntax':error instanceof ReferenceError?'reference':
                    error instanceof TypeError?'type':error instanceof RangeError?'range':'error';
                state={state:error.kind || fallback, local:snapshot};
                return;
            }
            let packed;
            if (job.op==='live' || job.op==='action') packed=typeof result==='string'?result:String(result==null?'':result);
            else if (job.op==='proxy') packed=typeof result==='string'?result:JSON.stringify(result==null?{}:result);
            else packed=JSON.stringify(parse(result));
            state={state:'done',result:packed,local:snapshot};
        };
        Promise.resolve().then(()=>job.kind==='Python'?globalThis.lgPython(job,request,body):runJs(job))
            .then(result=>finish(result,null),error=>finish(null,error || new Error('script')));
    }
    globalThis.lgStart=q=>{
        job=q;
        if (q.local && typeof q.local==='object' && !Array.isArray(q.local)) {
            for (const [k,v] of Object.entries(q.local)) localData.set(k,String(v));
        }
        execute();
    };
    globalThis.lgSupply=reply=>{ replies.set(missing.key,reply); execute(); };
    globalThis.lgState=()=>JSON.stringify(state);
})();
''
