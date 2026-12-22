/* Executed only in an empty AndroidX JS isolate. A synchronous guest request suspends
 * the lookup by recording the missing input. Replaying the entry with the answer
 * memoized keeps the guest API synchronous without a Java object bridge. */
(() => {
    const replies = new Map(), localData = new Map(), gbkCache = new Map();
    let state, job, missing, initialLocal, submissionIndex, changed, proxyData, denial, gbkMissing;
    const submissions = [];
    const fail = (kind,issue,halt=false) => {
        const error = new Error(kind);
        error.kind = kind;
        if (issue) error.uzIssue = issue;
        // Retain only these fixed values. A caught error may be mutated or
        // replaced by guest code before the entry point returns.
        if (halt && job.uzVideo) denial ??= {kind,uzIssue:issue};
        throw error;
    };
    const uzFailures = new Set(['uzEnvironment','uzUnsupported','uzRejected','uzFormat','uzFilter','uzPlayer',
        'changed','missing','method','module','rule','syntax','reference','type','range','error']);
    // The Android host provides GB18030 through a replayable request when it
    // sets globalThis.lgHostGbk before running the script. Results are cached
    // across replays of one query, then cleared for the next query.
    globalThis.lgHostGbkCall = (op, value) => {
        const key = op + '\u0000' + value;
        if (gbkCache.has(key)) return gbkCache.get(key);
        if (!gbkMissing) gbkMissing = {op, value, key};
        fail('gbk');
    };
    const uzIssues = new Set(('TYPE REF SYNTAX RANGE URI JSON UNDEF NOTFN MAP GET CHILD PARENT NEXT TRIM MATCH ' +
        'SPLIT REPLACE FIND TEXT ATTR NOHTML ATTRMISS ATTRINDEX ATTRNODE ATTRREAD ATTRCALL ATTRDATA DATACHILD ' +
        'HTML REMOVE CLONE SELECT URL BUFFER LIST CLASS METHOD OPTIONS DOM MESSAGE ' +
        'TOAST ENV SNIFF SNIFFORIGIN SNIFFOPTIONS SNIFFMULTI SNIFFHEADER SNIFFUA SNIFFSCRIPT SNIFFPAGE AUDIO MISSING FORMAT FILTER PLAYER UPSTREAM UNKNOWN BIND').split(' '));
    function failure(error,fallback) {
        if (!job.uzVideo) return {state:error.kind || fallback};
        const kind = error?.kind, issue = error?.uzIssue;
        const result = {state:uzFailures.has(kind) ? kind : fallback};
        // Keep a user-facing refusal in production without returning the UA
        // or allowing the player to retry the episode ID as a web page.
        if (job.op === 'player' && kind === 'uzUnsupported' && uzIssues.has(issue)) {
            if (issue === 'SNIFFUA') result.state = 'uzBrowser';
            else if (issue.startsWith('SNIFF') || issue === 'AUDIO') result.state = 'uzPageBlocked';
        }
        if (job._uzDiagnostic === true && uzIssues.has(issue)) result.issue = issue;
        return result;
    }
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
    // Buffer-mode replies come from the host's canonical Base64 encoder.
    // Decode straight into bytes instead of allocating a character array.
    const ranks=new Int16Array(128).fill(-1);
    for (let i=0;i<alphabet.length;i++) ranks[alphabet.charCodeAt(i)]=i;
    function byteCount(text) {
        return Math.floor(text.length*3/4)-(text.endsWith('==')?2:text.endsWith('=')?1:0);
    }
    function decodedBytes(text) {
        const bytes=new Uint8Array(byteCount(text));
        let offset=0, bits=0, value=0;
        for (let i=0;i<text.length;i++) {
            const code=text.charCodeAt(i);
            if (code===61) break;
            if (code>=128 || ranks[code]<0) fail('type');
            value=(value<<6)|ranks[code]; bits+=6;
            if (bits>=8) { bits-=8; bytes[offset++]=(value>>bits)&255; }
        }
        if (offset!==bytes.length) fail('type');
        return bytes;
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
        if (!options || typeof options!=='object') options = {};
        const method = String(options.method || (options.body != null || options.data != null || options.json != null ? 'POST' : 'GET')).toUpperCase();
        let headers = options.headers || options.header || {};
        if (headers instanceof Map) headers = Object.fromEntries(headers);
        else headers = { ...headers };
        let body = options.body, binary = false;
        if (body == null && options.json != null) {
            body = typeof options.json === 'string' ? options.json : JSON.stringify(options.json);
            if (!hasHeader(headers, 'content-type')) headers['Content-Type'] = 'application/json';
        }
        if (body == null && options.data != null) body = options.data;
        const query = [formEncode(options.params)];
        if ((method==='GET' || method==='HEAD') && body!=null) {
            if (body instanceof Uint8Array || body instanceof ArrayBuffer || options.json!=null) fail('method');
            query.push(formEncode(body));
            body=null;
        }
        if (body != null && typeof body !== 'string') {
            if (body instanceof Uint8Array || body instanceof ArrayBuffer) {
                const bytes = body instanceof Uint8Array ? body : new Uint8Array(body);
                body = binaryToBase64(bytes);
                binary = true;
            } else if (typeof body === 'object') {
                if (Object.entries(headers).some(([k,v])=>k.toLowerCase()==='content-type' && /\bjson\b/i.test(v)))
                    body = JSON.stringify(body);
                else {
                    body = formEncode(body);
                    if (!hasHeader(headers, 'content-type')) headers['Content-Type'] = 'application/x-www-form-urlencoded';
                }
            } else body = String(body);
        }
        if (body != null) body = String(body);
        const mode = Number(options.buffer) || (options.responseType==='arraybuffer' ? 1 : 0);
        const follow = ![false,0,'0','manual','error'].includes(options.redirect) && options.followRedirects!==false;
        return { method, headers, body, binary, query:query.filter(Boolean).join('&'),
            buffer:mode===1 || mode===2 ? mode : 0, follow };
    }
    function enrich(raw, url) {
        const source = raw && raw.content != null ? String(raw.content) : '';
        const content = raw?.buffer===1 ? decodedBytes(source) : source;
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
        if (url && typeof url==='object' && typeof url.url==='string') {
            options = {...url,...options};
            url = url.url;
        }
        const opt = optionsOf(options);
        if (!['GET','POST','PUT','HEAD','PATCH','DELETE'].includes(opt.method)) fail('method');
        url = normalizeRequestUrl(url).split('#',1)[0];
        if (opt.query) url+=(url.includes('?') ? /[?&]$/.test(url)?'':'&' : '?')+opt.query;
        const headers = opt.headers || {};
        const key = JSON.stringify([opt.method, url, headers, opt.body || '', opt.binary, opt.buffer, opt.follow]);
        // Each missing response restarts the synchronous guest entry. A request
        // with a changing body or nonce must never resubmit a completed action.
        const submit = job.op==='action' || job._singleAttempt===true || (opt.method!=='GET' && opt.method!=='HEAD');
        const position = submit ? submissionIndex++ : -1;
        if (submit && submissions[position] !== undefined && submissions[position] !== key) {
            changed=true;
            fail('changed');
        }
        if (replies.has(key)) {
            if (submit) submissions[position]=key;
            return enrich(replies.get(key), url);
        }
        if (!missing) missing = { url, headers, method: opt.method, body: opt.body || '', key,
            binary:opt.binary, buffer:opt.buffer, follow:opt.follow, position };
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
    // Only aliases for modules already implemented by this isolate. A relative
    // name never authorizes a download, path traversal or dynamic import.
    const builtins = new Set(['catvod','cat','cheerio','crypto-js','crypto.js','cryptojs','uri','gbk','htmlparser2','url','http','net']);
    const assets = new Map([['cheerio.min.js','cheerio'],['cheerio.js','cheerio'],
        ['cat.js','cat'],['crypto-js.js','crypto-js'],['crypto.js','crypto.js'],['uri.min.js','uri'],['uri.js','uri'],
        ['gbk.js','gbk'],['http.js','http'],['net.js','net']]);
    function moduleId(raw) {
        if (builtins.has(raw)) return raw;
        const path=/^(?:assets:\/\/js\/lib\/|\.\/)([a-z0-9.-]+)$/i.exec(String(raw));
        const candidate=path && assets.get(path[1]);
        if (!candidate) fail('module');
        return candidate;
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
        const cheerio = {load:selectors.load};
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
            clearItem:k=>local.delete(job.key,k),
            page:(page,pagecount,limit,total,list)=>({page,pagecount,limit,total,list}),
            ...selectors,
            jsp:{pdfh:selectors.pdfh,pdfa:selectors.pdfa,pd:selectors.pd}
        };
        env.UA=env.MOBILE_UA;
        env.require=raw=>{
            const name=moduleId(raw);
            if (name==='catvod') return env;
            if (name==='cat') return {Crypto:cryptojs,Uri:modules.uri,cheerio,load:selectors.load};
            if (name==='cheerio') return { ...cheerio, default:cheerio };
            if (name==='net' || name==='http') {
                const http=(url,opts)=>request(url,opts);
                return Object.assign(http,{http,request:http,req:http,default:http,get:env.get,post:env.post});
            }
            if (modules[name]) return modules[name];
            if (name==='url') return { URL: modules.uri?.URI, URLSearchParams:globalThis.URLSearchParams };
            fail('module');
        };
        return env;
    }
    function load(source,env) {
        const aliases=[];
        const code=String(source||'').replace(/^\s*import\s+([^;]+?)\s+from\s+['"]([^'"]+)['"]\s*;?/gm,(_all,what,from)=>{
            const target = JSON.stringify(moduleId(from));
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
            return 'require('+JSON.stringify(moduleId(from))+');';
        }).replace(/(?:^|(?<=;))\s*export\s*\{([^{};]*)\}\s*;?/gm,(_all,fields)=>{
            for (const spec of fields.split(',').map(s=>s.trim()).filter(Boolean)) {
                const match=/^([a-zA-Z_$][\w$]*)(?:\s+as\s+([a-zA-Z_$][\w$]*))?$/.exec(spec);
                if (!match) fail('module');
                aliases.push(JSON.stringify(match[2]||match[1])+':'+match[1]);
            }
            return '';
        }).replace(/\bexport\s+default\s+/g,'module.exports = ')
          .replace(/\bexport\s+(?=(?:async\s+)?(?:function|class|const|let|var)\s)/g,'');
        const module={exports:{}};
        const names=['init','home','homeVod','category','search','detail','homeContent','homeVideoContent',
            'categoryContent','searchContent','detailContent','playerContent','liveContent','proxyLocal',
            'play','player','getPlay','live','handleProxy','proxy','action','destroy'];
        const expose=names.map(k=>k+':typeof '+k+'==="function"?'+k+':undefined').concat(aliases).join(',');
        const scope={...env, module, exports:module.exports, require:env.require};
        const factory=new Function('__scope','with(__scope){'+code+'\n;'+
          'if(typeof __jsEvalReturn==="function")return __jsEvalReturn();'+
          'if(typeof __jsEvalReturn==="object")return __jsEvalReturn;'+
          'if(typeof rule==="object")return {__rule:rule};'+
          'if(typeof spider==="object")return spider;'+
          'if(typeof module.exports==="function"||Object.keys(module.exports).length)return module.exports;'+
          'return {'+expose+'};}');
        const exported=factory(scope);
        const value=exported?.default ?? exported;
        // Direct rule functions close over this particular script scope.
        // Bind input and result slots there, without writing any VM globals.
        if (value?.__rule) return {__rule:value.__rule,bindings:scope};
        if (typeof value==='function') return value.prototype ? new value() : value();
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
        const bytes=value instanceof Uint8Array ? value : new Uint8Array(value);
        const parts=[];
        for(let start=0;start<bytes.length;start+=12288) {
            const end=Math.min(bytes.length,start+12288);
            let segment='';
            for (let i=start;i<end;i+=3) {
                const triple=(bytes[i]<<16)|(bytes[i+1]<<8)|bytes[i+2];
                segment+=alphabet[(triple>>18)&63]+alphabet[(triple>>12)&63]+
                    (i+1<end?alphabet[(triple>>6)&63]:'=')+(i+2<end?alphabet[triple&63]:'=');
            }
            parts.push(segment);
        }
        return parts.join('');
    }
    function proxyBody(value) {
        const bytes=value instanceof Uint8Array ? value : new Uint8Array(value);
        // Keep the data out of the JSON reply. The host reads it in bounded
        // chunks from this same isolate without executing the provider again.
        return job._binaryProxy && bytes.length>131072 ? bytes : binaryToBase64(bytes);
    }
    function proxyResult(result) {
        if (result == null) fail('missing');
        if (result instanceof Uint8Array || result instanceof ArrayBuffer)
            return {status:200,contentType:'application/octet-stream',headers:{},body:proxyBody(result),base64:true};
        if (typeof result === 'string') {
            if (/^https?:\/\//i.test(result.trim()))
                return { status: 302, contentType: 'text/plain', headers: { Location: result.trim() }, body: '' };
            return { status: 200, contentType: 'text/plain; charset=utf-8', headers: {}, body: result, base64: false };
        }
        if (Array.isArray(result) && result.length > 0 && result.every(x => typeof x === 'number')) {
            return { status: 200, contentType: 'application/octet-stream', headers: {},
                body: proxyBody(result), base64: true };
        }
        if (Array.isArray(result)) {
            let status = 200, contentType = 'application/octet-stream', headers = {}, body = '', isBinary = false;
            result.forEach((item, index) => {
                if (item == null) return;
                if (typeof item === 'number') { if (index === 0 && item >= 200 && item <= 599) status = item; }
                else if (typeof item === 'string') {
                    if (index<=1 && /^[A-Za-z0-9.+-]+\/[A-Za-z0-9.+-]+(?:\s*;.*)?$/.test(item)) contentType = item;
                    else if (!body) body = item;
                } else if (item instanceof Uint8Array || item instanceof ArrayBuffer || Array.isArray(item)) {
                    body = proxyBody(item); isBinary = true;
                } else if (typeof item === 'object') headers = item;
            });
            return { status, contentType, headers, body, base64: isBinary };
        }
        if (typeof result === 'object') {
            if (result.body instanceof Uint8Array || result.body instanceof ArrayBuffer || Array.isArray(result.body))
                return {...result,body:proxyBody(result.body),base64:true};
            if (result.status != null || result.contentType || result.body != null) return result;
            if (result.url) return { status: 302, contentType: 'text/plain', headers: { Location: result.url }, body: '' };
            return result;
        }
        return { status: 200, contentType: 'text/plain; charset=utf-8', headers: {}, body: String(result), base64: false };
    }
    function catalogPage(doc) {
        const fields=['list','data','result','videos','vod_list','search_list',
            'items','rows','records','video_list','vodlist','searchList'];
        const categories=['class','classes','type_list','types','categories'];
        let found=false, target=doc, remaining=512*1024;
        for (let depth=0;target && typeof target==='object' && depth<5;depth++) {
            if (Array.isArray(target)) return {rows:target,found:true,target:doc};
            const code=String(target.code || '').trim().toLowerCase();
            if (String(target.success).toLowerCase()==='false' ||
                ['failed','error','denied'].includes(String(target.status || '').trim().toLowerCase()) ||
                ['fail','error','denied'].includes(code) || Number(code)<0 || (Number(code)>=400 && Number(code)<600))
                return {found:true,denied:true,target};
            // Inspect the same bounded data/result and list containers as
            // CatalogContainers. A complete response must not cause a second
            // native recommendation request, even when it was JSON-encoded.
            for (const field of [...fields,...categories]) {
                const value=target[field];
                if (typeof value!=='string' || value.length>remaining) continue;
                const text=value.trim(), object=field==='data' || field==='result';
                if (!(text.startsWith('[') && text.endsWith(']')) &&
                    !(object && text.startsWith('{') && text.endsWith('}'))) continue;
                remaining-=value.length;
                try { target[field]=JSON.parse(text); } catch (_) {}
            }
            found=found || categories.some(k=>Array.isArray(target[k]));
            const key=fields.find(k=>Array.isArray(target[k]));
            if (key && target[key].length) return {rows:target[key],found:true,target};
            const child=target.data || target.result;
            const interactive=['action','qrcode','qr','options','option','fields','imageUrl','qrUrl',
                'qrcodeUrl','qrcodeContent'].some(k=>target[k]!=null) ||
                /^(?:qrcode|qr|image|img|input|edit|menu|select|msg|dialog)$/i.test(target.type) ||
                /请先|请登录|需登录|需要登录|未登录|扫码|请授权/.test(target.msg || target.message);
            if (interactive || (!found && !key && (!child || typeof child!=='object') &&
                (target.msg!=null || target.message!=null)))
                return {interaction:true,found:true,target};
            if (key) return {rows:target[key],found:true,target};
            if (!child || typeof child!=='object') break;
            target=child;
        }
        return {found,target};
    }
    const hostRows=['list','data','result','videos','vod_list','search_list'];
    const rowAliases=['items','rows','records','video_list','vodlist','searchList'];
    const pageCountAliases=['pageCount','totalPages','total_pages','pages'];
    const pageAliases=['pageNo','pageNum','currentPage'];
    const present=value=>value!=null && value!=='';
    function normalizeCatalog(result,page,withPage) {
        if (result == null) return result;
        if (Array.isArray(result)) return {list:result};
        if (typeof result!=='object') return result;
        const seen=new Set();
        let current=result, hasPage=false;
        for (let depth=0;depth<4 && current && typeof current==='object' && !Array.isArray(current);depth++) {
            if (seen.has(current)) break;
            seen.add(current);
            if (!present(current.pagecount)) {
                const alias=pageCountAliases.find(k=>present(current[k]));
                if (alias) current.pagecount=current[alias];
            }
            if (!present(current.page)) {
                const alias=pageAliases.find(k=>present(current[k]));
                if (alias) current.page=current[alias];
            }
            if (present(current.page)) hasPage=true;
            const hostKey=hostRows.find(k=>Array.isArray(current[k]));
            const aliasKey=hostKey ? null : rowAliases.find(k=>Array.isArray(current[k]));
            if (hostKey || aliasKey) {
                if (aliasKey && !Array.isArray(current.list)) current.list=current[aliasKey];
                break;
            }
            const child=current.data && typeof current.data==='object' && !Array.isArray(current.data)
                ? current.data
                : current.result && typeof current.result==='object' && !Array.isArray(current.result)
                    ? current.result : null;
            if (!child) break;
            current=child;
        }
        if (withPage && !hasPage) result.page=page;
        return result;
    }
    async function runJs(q) {
        const env=context();
        if (q.uzVideo) return await globalThis.lgUzVideo(q,env,fail);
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
                let initial=await call('home','homeContent',[true],true);
                initial=normalizeCatalog(initial,q.page,false);
                const home=Array.isArray(initial)?{list:initial}:initial;
                const primary=catalogPage(home);
                if(!primary.rows?.length && !primary.interaction && !primary.denied) {
                    const extra=normalizeCatalog(await call('homeVod','homeVideoContent',[],true),q.page,false);
                    const secondary=catalogPage(extra);
                    if (!primary.found && secondary.found) return extra;
                    if (secondary.rows?.length) primary.target.list=secondary.rows;
                }
                if (!primary.found) fail('missing');
                return home;
            }
            case 'category':
                return normalizeCatalog(await call('category','categoryContent',
                    [q.value,cat?String(q.page):q.page,true,q.filters]),q.page,true);
            case 'search': {
                const args=[q.value,false,cat?String(q.page):q.page];
                if (!cat && typeof provider.search==='function' && !provider.searchContent &&
                    provider.search.length===2) {
                    args[0]=q.value; args[1]=q.page; args.length=2;
                }
                return normalizeCatalog(await call('search','searchContent',args),q.page,true);
            }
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
        gbkMissing=null;
        denial=null;
        changed=false;
        proxyData=null;
        submissionIndex=0;
        // Replay starts from the same committed snapshot. A script increment
        // before a network call is applied exactly once when that action ends.
        localData.clear();
        for (const [key,value] of initialLocal) localData.set(key,value);
        state={state:'wait'};
        const finish=(result,error)=>{
            if (changed) { state={state:'changed'}; return; }
            // A UZ guest can catch a denied capability or race it with a
            // request. Never forward queued IO after a terminal denial.
            if (job.uzVideo && (denial || error?.kind==='uzEnvironment' || error?.kind==='uzUnsupported')) {
                missing=null;
                state=failure(denial || error,'uzUnsupported');
                return;
            }
            if (missing) { state={state:'get',url:missing.url,headers:missing.headers,method:missing.method,
                body:missing.body,binary:missing.binary,buffer:missing.buffer,follow:missing.follow}; return; }
            if (gbkMissing) { state={state:'gbk',op:gbkMissing.op,value:gbkMissing.value}; return; }
            if (error) {
                // Never return script messages, stack traces, addresses or variable
                // names across the sandbox boundary.
                const fallback=error instanceof SyntaxError?'syntax':error instanceof ReferenceError?'reference':
                    error instanceof TypeError?'type':error instanceof RangeError?'range':'error';
                state=failure(error,fallback);
                return;
            }
            let packed;
            if (job.op==='live' || job.op==='action') packed=result!=null && typeof result==='object'
                ?JSON.stringify(result):String(result??'');
            else if (job.op==='proxy') {
                if (job._binaryProxy && result?.base64===true && (result.body instanceof Uint8Array ||
                    (typeof result.body==='string' && result.body.length>131072))) {
                    proxyData=result.body;
                    result={...result,body:''};
                }
                packed=typeof result==='string'?result:JSON.stringify(result==null?{}:result);
            }
            else packed=JSON.stringify(parse(result));
            state={state:'done',result:packed,local:Object.fromEntries(localData.entries())};
            if (proxyData) state.proxyBytes=typeof proxyData==='string'?byteCount(proxyData):proxyData.length;
        };
        Promise.resolve().then(()=>job.kind==='Python'?globalThis.lgPython(job,request,body):runJs(job))
            .then(result=>finish(result,null),error=>finish(null,error || new Error('script')))
            .catch(()=>{ state={state:'type'}; });
    }
    globalThis.lgStart=q=>{
        job=q;
        replies.clear();
        gbkCache.clear();
        gbkMissing=null;
        submissions.length=0;
        initialLocal=q.local && typeof q.local==='object' && !Array.isArray(q.local)
            ? Object.entries(q.local).map(([k,v])=>[k,String(v)]) : [];
        execute();
    };
    globalThis.lgSupply=reply=>{
        if (missing.position>=0) submissions[missing.position]=missing.key;
        replies.set(missing.key,{...reply,buffer:missing.buffer});
        execute();
    };
    globalThis.lgSupplyGbk=reply=>{
        if (gbkMissing) {
            gbkCache.set(gbkMissing.key,reply.result);
            gbkMissing=null;
        }
        execute();
    };
    globalThis.lgState=()=>JSON.stringify(state);
    globalThis.lgProxyPart=(offset,length)=>{
        if (state.state!=='done' || !proxyData || offset%3!==0 || offset<0 || length<1 ||
            length>384*1024 || offset+length>state.proxyBytes) return '';
        return typeof proxyData==='string'
            ?proxyData.slice(offset/3*4,Math.ceil((offset+length)/3)*4)
            :binaryToBase64(proxyData.subarray(offset,offset+length));
    };
})();
''
