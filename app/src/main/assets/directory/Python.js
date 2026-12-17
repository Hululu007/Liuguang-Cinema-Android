/* Python support is a fixed interpreter in the same isolated VM as the JS directories.
 * Pure Python catalog modules only. Files, sockets and package installation are absent. */
(() => {
    const files=Sk.builtinFiles.files;
    files["src/lib/base/__init__.py"]="# directory";
    files["src/lib/base/spider.py"]=[
        "import requests, re",
        "class Spider:",
        "    def init(self, extend=''): self.extend = extend",
        "    def getName(self): return 'Spider'",
        "    def fetch(self, url, params=None, headers=None, **kwargs):",
        "        return requests.get(url, params=params, headers=headers, **kwargs)",
        "    def req(self, url, headers=None, **kwargs): return self.fetch(url, headers=headers, **kwargs)",
        "    def regStr(self, src, regex, index=1):",
        "        result = re.search(regex,src)",
        "        return result.group(index) if result else ''",
        "    def log(self,*args): pass",
        "    def getDependence(self): return []",
        "    def playerContent(self, flag, id, vipFlags=None): return ''",
        "    def liveContent(self, url): return ''",
        "    def proxyLocal(self, params=None): return None",
        "    def proxy(self, params=None): return self.proxyLocal(params)",
        "    def action(self, action): return ''",
        "    def destroy(self): pass"
    ].join('\n');
    files["src/lib/requests.py"]=[
        "import json",
        "class Response:",
        "    def __init__(self,data):",
        "        self.text = data['content']",
        "        self.content = self.text.encode('utf-8')",
        "        self.status_code = data['code']",
        "        self.url = data['url']",
        "        self.headers = data['headers']",
        "        self.ok = True",
        "        self.encoding = 'utf-8'",
        "    def json(self): return json.loads(self.text)",
        "    def raise_for_status(self): pass",
        "def get(url, params=None, headers=None, **kwargs):",
        "    return Response(_lgget(url, params or {}, headers or {}))",
        "def post(url, data=None, json=None, headers=None, params=None, **kwargs):",
        "    import urllib.parse as _parse",
        "    h = dict(headers or {})",
        "    body = ''",
        "    if json is not None:",
        "        body = _lgstring(json)",
        "        if not any(k.lower() == 'content-type' for k in h): h['Content-Type'] = 'application/json'",
        "    elif data is not None:",
        "        if isinstance(data, dict): body = _parse.urlencode(data)",
        "        else: body = data if isinstance(data, str) else data.decode('utf-8') if hasattr(data,'decode') else str(data)",
        "        if not any(k.lower() == 'content-type' for k in h): h['Content-Type'] = 'application/x-www-form-urlencoded'",
        "    return Response(_lgpost(url, params or {}, h, body))",
        "class Session:",
        "    def get(self,*args,**kwargs): return get(*args,**kwargs)",
        "    def post(self,*args,**kwargs): return post(*args,**kwargs)"
    ].join('\n');
    files["src/lib/json/__init__.py"]=[
        "def loads(text, **kwargs): return _lgparse(text)",
        "def dumps(value, **kwargs): return _lgstring(value)"
    ].join('\n');
    files["src/lib/base64.py"]=[
        "def b64encode(data): return bytes(_lgencode(list(data)))",
        "def b64decode(data): return bytes(_lgdecode(list(data.encode('ascii') if isinstance(data,str) else data)))"
    ].join('\n');
    files["src/lib/urllib/parse.py"]=[
        "def quote(value,safe='/'): return _lgquote(value,safe)",
        "def quote_plus(value,safe=''): return quote(value,safe).replace('%20','+')",
        "def unquote(value): return _lgunquote(value)",
        "def unquote_plus(value): return unquote(value.replace('+',' '))",
        "def urlencode(params): return '&'.join([quote_plus(str(k))+'='+quote_plus(str(v)) for k,v in params.items()])",
        "def urljoin(base, url): return _lgurljoin(base, url)",
        "def parse_qsl(qs, keep_blank_values=False): return [tuple(x) for x in _lgparseqs(qs)]",
        "def parse_qs(qs, keep_blank_values=False):",
        "    result = {}",
        "    for k,v in parse_qsl(qs, keep_blank_values): result.setdefault(k,[]).append(v)",
        "    return result"
    ].join('\n');
    // Path operations are virtual string transformations. File and process access
    // remain absent, including when a provider imports os just to set a module path.
    files["src/lib/os/__init__.py"]=[
        "from os import path","sep = '/'","environ = {}","name = 'posix'",
        "def getcwd(): return '/'",
        "def getenv(name, default=None): return default"
    ].join('\n');
    files["src/lib/os/path.py"]=[
        "def dirname(name): return name.rpartition('/')[0]",
        "def basename(name): return name.rpartition('/')[2]",
        "def join(*parts): return '/'.join(parts).replace('//','/')",
        "def abspath(name): return '/' + name.lstrip('/')",
        "def exists(name): return False",
        "def isfile(name): return False"
    ].join('\n');
    files["src/lib/os.py"]="import _lgpath as path\nenviron = {}\nsep='/'\ndef getcwd(): return '/'\n";
    files["src/lib/_lgpath.py"]=files["src/lib/os/path.py"];
    files["src/lib/uuid.py"]=[
        "class UUID:",
        "    def __init__(self,s): self.value = s; self.hex = s.replace('-','')",
        "    def __str__(self): return self.value",
        "def uuid4(): return UUID(_lguuid())"
    ].join('\n');
    files["src/lib/hashlib.py"]=[
        "class _hash:",
        "    _alg = 'md5'",
        "    def __init__(self,data=b''): self.value = list(data)",
        "    def update(self,data): self.value.extend(list(data))",
        "    def hexdigest(self): return _lghash(self._alg, self.value)",
        "    def digest(self):",
        "        value = self.hexdigest()",
        "        return bytes([int(value[i:i+2],16) for i in range(0,len(value),2)])"
        ,
        "class md5(_hash): _alg = 'md5'",
        "class sha1(_hash): _alg = 'sha1'",
        "class sha256(_hash): _alg = 'sha256'"
    ].join('\n');
    // RFC 1321 byte checksum used by older catalog APIs. Never used for trust.
    function md5(input) {
        if(input.length>1048576) throw {kind:'method'};
        const bytes = new Uint8Array((input.length+72)&~63);
        bytes.set(input);
        bytes[input.length]=128;
        const view=new DataView(bytes.buffer);
        view.setUint32(bytes.length-8,input.length*8,true);
        const s=[7,12,17,22,5,9,14,20,4,11,16,23,6,10,15,21];
        let state=new Uint32Array([0x67452301,0xefcdab89,0x98badcfe,0x10325476]);
        for(let p=0;p<bytes.length;p+=64) {
            let [a,b,c,d]=state;
            for(let i=0;i<64;i++) {
                const f=i<16?((b&c)|(~b&d)):i<32?((d&b)|(~d&c)):i<48?(b^c^d):(c^(b|~d));
                const g=(i<16?i:i<32?5*i+1:i<48?3*i+5:7*i)&15;
                const n=s[(i>>4)*4+(i&3)];
                const k=Math.floor(Math.abs(Math.sin(i+1))*4294967296);
                const v=(a+f+k+view.getUint32(p+g*4,true))|0;
                [a,b,c,d]=[d,(b+((v<<n)|(v>>>(32-n))))|0,b,c];
            }
            state[0]+=a;state[1]+=b;state[2]+=c;state[3]+=d;
        }
        const out=new DataView(new ArrayBuffer(16));
        state.forEach((v,i)=>out.setUint32(i*4,v,true));
        return Array.from(new Uint8Array(out.buffer),v=>v.toString(16).padStart(2,'0')).join('');
    }
    const read=name=>{
        if (Object.prototype.hasOwnProperty.call(files,name)) return files[name];
        throw new Error("Unavailable module");
    };
    const map = fn => new Sk.builtin.func(function(...args){
        const value=fn(...args.map(a=>Sk.ffi.remapToJs(a)));
        return Sk.ffi.remapToPy(value);
    });
    function sha1Fallback(input) {
        const data = Array.from(input, v => Number(v) & 255), len = data.length;
        const total = (len + 72) & ~63, bytes = new Uint8Array(total);
        bytes.set(data); bytes[len] = 128;
        const view = new DataView(bytes.buffer), bits = len * 8;
        view.setUint32(total - 8, Math.floor(bits / 0x100000000), false);
        view.setUint32(total - 4, bits >>> 0, false);
        let h0=0x67452301,h1=0xefcdab89,h2=0x98badcfe,h3=0x10325476,h4=0xc3d2e1f0;
        const w = new Uint32Array(80), rotl = (x,n)=>((x<<n)|(x>>>(32-n)))>>>0;
        for (let p=0;p<total;p+=64) {
            for (let i=0;i<16;i++) w[i]=view.getUint32(p+i*4,false);
            for (let i=16;i<80;i++) w[i]=rotl(w[i-3]^w[i-8]^w[i-14]^w[i-16],1);
            let a=h0,b=h1,c=h2,d=h3,e=h4;
            for (let i=0;i<80;i++) {
                let f,k;
                if(i<20){f=(b&c)|(~b&d);k=0x5a827999;} else if(i<40){f=b^c^d;k=0x6ed9eba1;}
                else if(i<60){f=(b&c)|(b&d)|(c&d);k=0x8f1bbcdc;} else {f=b^c^d;k=0xca62c1d6;}
                const t=(rotl(a,5)+f+e+k+w[i])>>>0;
                e=d;d=c;c=rotl(b,30);b=a;a=t;
            }
            h0=(h0+a)>>>0;h1=(h1+b)>>>0;h2=(h2+c)>>>0;h3=(h3+d)>>>0;h4=(h4+e)>>>0;
        }
        return [h0,h1,h2,h3,h4].map(v=>[v>>>24&255,v>>>16&255,v>>>8&255,v&255]).flat().map(v=>v.toString(16).padStart(2,'0')).join('');
    }
    function sha256Fallback(input) {
        if (globalThis.lgCrypto) return globalThis.lgCrypto.sha256Hex(Array.from(input, v => Number(v) & 255));
        return '';
    }
    function digestHook(algorithm,input) {
        const bytes = Array.from(input || [], v => typeof v === 'string' ? v.charCodeAt(0) & 255 : Number(v) & 255);
        if (globalThis.lgCrypto) return algorithm === 'md5' ? globalThis.lgCrypto.md5Hex(bytes)
            : algorithm === 'sha1' ? globalThis.lgCrypto.sha1Hex(bytes) : globalThis.lgCrypto.sha256Hex(bytes);
        if (algorithm === 'md5') return md5(bytes);
        if (algorithm === 'sha1') return sha1Fallback(bytes);
        return sha256Fallback(bytes);
    }
    function charset(input,encode) {
        let out=[], value=0, size=0;
        const alphabet='ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
        for(const c of input) {
            const n=encode?c:alphabet.indexOf(String.fromCharCode(c));
            if(n<0) continue;
            value=(value<<(encode?8:6))|n;
            size+=encode?8:6;
            const width=encode?6:8;
            while(size>=width) {
                size-=width;
                out.push(encode?alphabet.charCodeAt((value>>size)&63):(value>>size)&255);
            }
        }
        if(encode && size) out.push(alphabet.charCodeAt((value<<(6-size))&63));
        if(encode) while(out.length%4) out.push(61);
        return out;
    }
    globalThis.lgPython = async (q,request)=>{
        Sk.configure({__future__:Sk.python3,output:()=>{},read,execLimit:2500,killableWhile:true,killableFor:true,
            inputfun:()=>{throw new Error("No input");}});
        let uuidIndex=0;
        Sk.builtins._lguuid=map(()=>{
            if(uuidIndex>=q.nonces.length)throw {kind:'method'};
            return q.nonces[uuidIndex++];
        });
        Sk.builtins._lgmd5=map(input=>digestHook('md5',input));
        Sk.builtins._lghash=map((algorithm,input)=>digestHook(String(algorithm),input));
        Sk.builtins._lgparse=map(s=>JSON.parse(s));
        Sk.builtins._lgstring=map(s=>JSON.stringify(s));
        Sk.builtins._lgencode=map(s=>charset(s,true));
        Sk.builtins._lgdecode=map(s=>charset(s,false));
        Sk.builtins._lgquote=map((s,safe)=>Array.from(String(s),c=>String(safe).includes(c)?c:encodeURIComponent(c)).join(''));
        Sk.builtins._lgunquote=map(s=>decodeURIComponent(s));
        Sk.builtins._lgget=map((address,params,headers)=>{
            const query=Object.entries(params||{}).map(([k,v])=>encodeURIComponent(k)+'='+encodeURIComponent(v)).join('&');
            const url=address+(query?(address.includes('?')?'&':'?')+query:'');
            return request(url,{headers});
        });
        Sk.builtins._lgpost=map((address,params,headers,body)=>{
            const query=Object.entries(params||{}).map(([k,v])=>encodeURIComponent(k)+'='+encodeURIComponent(v)).join('&');
            const url=address+(query?(address.includes('?')?'&':'?')+query:'');
            const clean = {};
            for (const [k,v] of Object.entries(headers||{})) clean[String(k)] = String(v);
            return request(url,{method:'POST',headers:clean,body:String(body||'')});
        });
        Sk.builtins._lgurljoin=map((base,url)=>{
            const value=String(url||'');
            if(!value) return String(base||'');
            if(/^[a-z][\w+.-]*:\/\//i.test(value)) return value;
            const m=/^([a-z][\w+.-]*:)?\/\/([^/?#]*)([^?#]*)/i.exec(String(base||''));
            if(!m) return value;
            if(value.startsWith('//')) return (m[1]||'')+value;
            if(value.startsWith('?')) return (m[1]||'')+'//'+m[2]+m[3]+value;
            if(value.startsWith('#')) return String(base||'')+value;
            let path=value.startsWith('/')?value:m[3].slice(0,m[3].lastIndexOf('/')+1)+value;
            const out=[];
            for(const part of path.split('/')) { if(part==='..') out.pop(); else if(part && part!=='.') out.push(part); }
            return (m[1]||'')+'//'+m[2]+'/'+out.join('/');
        });
        Sk.builtins._lgparseqs=map(query=>{
            const out=[];
            for(const pair of String(query||'').split('&')) {
                if(!pair) continue;
                const at=pair.indexOf('=');
                const k=at<0?pair:pair.slice(0,at), v=at<0?'':pair.slice(at+1);
                try { out.push([decodeURIComponent(k.replace(/\+/g,' ')), decodeURIComponent(v.replace(/\+/g,' '))]); }
                catch (_) { out.push([k,v]); }
            }
            return out;
        });
        const ext=typeof q.ext==='string'?q.ext:JSON.stringify(q.ext);
        const value=JSON.stringify(String(q.value));
        const page=JSON.stringify(String(q.page));
        const args=JSON.stringify(JSON.stringify(q.filters||{}));
        const footer=[
            "import json as _lgjson",
            "_lgsite = Spider()",
            "_lgsite.siteKey = "+JSON.stringify(String(q.key)),
            "_lgsite.init("+JSON.stringify(ext)+")",
            "def _lgobj(v): return _lgjson.loads(v) if isinstance(v,str) else v"
        ];
        switch (q.op) {
            case "home":
                footer.push("_lgres = _lgobj(_lgsite.homeContent(True)) or {}",
                    "if not _lgres.get('list') and hasattr(_lgsite,'homeVideoContent'):",
                    "    _lghome = _lgobj(_lgsite.homeVideoContent()) or {}",
                    "    _lgres['list'] = _lghome.get('list',[])");
                break;
            case "category":
                footer.push("_lgres = _lgsite.categoryContent("+value+","+page+",True,_lgjson.loads("+args+"))");
                break;
            case "search":
                footer.push("try: _lgres = _lgsite.searchContent("+value+",False,"+page+")",
                    "except TypeError: _lgres = _lgsite.searchContent("+value+",False)");
                break;
            case "detail": footer.push("_lgres = _lgsite.detailContent(["+value+"])"); break;
            case "player": {
                const flag=JSON.stringify(String(q.flag||''));
                const id=JSON.stringify(String(q.id||q.value||''));
                const vip=JSON.stringify((q.vip||[]).map(String));
                footer.push("_lgres = _lgsite.playerContent("+flag+","+id+","+vip+")");
                break;
            }
            case "live": footer.push("_lgres = _lgsite.liveContent("+value+")"); break;
            case "action": footer.push("_lgres = _lgsite.action("+value+")"); break;
            default: throw {kind:'method'};
        }
        try {
            const app=await Sk.misceval.asyncToPromise(()=>Sk.importMainWithBody('<catalog>',false,
                "__file__='/catalog.py'\n"+q.main+'\n'+footer.join('\n'),true));
            return Sk.ffi.remapToJs(app.$d._lgres);
        } catch (error) {
            const name=error?.tp$name||error?.constructor?.name||'';
            if (name==='SyntaxError'||name==='IndentationError') throw {kind:'syntax'};
            if (name==='ImportError'||name==='ModuleNotFoundError'||name==='NotImplementedError') throw {kind:'module'};
            if (name==='AttributeError') throw {kind:'missing'};
            throw error;
        }
    };
})();
''
