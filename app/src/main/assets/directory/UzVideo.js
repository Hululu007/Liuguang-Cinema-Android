/* UZ public video protocol adapter. The host loads this only inside an
 * AndroidX isolate for an individually reviewed script. Requests and storage
 * use Directory.js so replay budgets and per-site key limits still apply. */
(() => {
    const record = value => value !== null && typeof value === 'object' && !Array.isArray(value);
    const valueOf = value => typeof value === 'string' || typeof value === 'number' ? String(value).trim() : '';
    const active = value => value === true || value === 1 || value === '1' || value === 'true';
    const classes = factory => class {
        constructor(values) { Object.assign(this, factory(), record(values) ? values : {}); }
    };
    const reply = factory => classes(() => ({ error:'', data:factory() }));
    const videoFields = ['vod_id','vod_name','vod_play_from','vod_play_url','vod_pic','type_name',
        'vod_remarks','topRightRemarks','vod_douban_score','vod_lang','vod_year','vod_actor',
        'vod_director','vod_content','vod_area'];
    const details = () => Object.fromEntries(videoFields.map(key => [key,'']));
    const baseArgs = () => ({url:'',page:1,searchWord:'',flag:''});
    const subclass = () => ({class:[],filter:[]});
    const operations = ['getClassList','getSubclassList','getVideoList','getSubclassVideoList',
        'searchVideo','getVideoDetail','getVideoPlayUrl'];

    // A provider often catches a runtime error and returns it in rep.error.
    // Keep only known method families and exception classes inside the isolate.
    // A provider string may contain a URL, credentials or an arbitrary message.
    function issueOf(error,trace) {
        const text = String(error?.message || error || '').slice(0,1024);
        const absent = /\b(?:cannot (?:read|set) propert(?:y|ies)(?: ['"][^'"]{0,64}['"])? of (?:null|undefined)|null is not an object|undefined is not an object)/i.test(text);
        if (absent || /\bis not a function\b/i.test(text)) {
            const method = absent ? /(?:reading |setting |property )['"]([a-z0-9_$]{1,32})['"]/i.exec(text)?.[1]
                : /(?:^|[^a-zA-Z0-9_$])([a-zA-Z_$][\w$]*)\s+is not a function\b/i.exec(text)?.[1];
            switch (method) {
                case 'map': return 'MAP';
                case 'get': case 'toArray': return 'GET';
                case 'children': case 'childNodes': case 'siblings': case 'contents':
                case 'firstChild': case 'lastChild': return 'CHILD';
                case 'parent': case 'parents': case 'parentNode': case 'closest': return 'PARENT';
                case 'next': case 'prev': case 'nextAll': case 'prevAll':
                case 'previousSibling': case 'nextSibling': return 'NEXT';
                case 'trim': return 'TRIM';
                case 'match': case 'matchAll': return 'MATCH';
                case 'split': return 'SPLIT';
                case 'replace': case 'replaceAll': return 'REPLACE';
                case 'find': case 'filter': return 'FIND';
                case 'text': case 'textContent': case 'innerText': return 'TEXT';
                case 'data':
                    if (!absent) return 'ATTRCALL';
                    return trace?.last === 'CHILD' ? 'DATACHILD' : 'ATTRDATA';
                case 'attr': case 'prop': case 'getAttribute': case 'hasAttribute':
                case 'attribs': case 'attrs': case 'attributes':
                    if (!absent) return 'ATTRCALL';
                    if (trace?.last === 'MISS') return trace.empty ? 'NOHTML' : 'ATTRMISS';
                    if (trace?.last === 'INDEX') return 'ATTRINDEX';
                    if (method === 'attribs' || method === 'attrs' || method === 'attributes')
                        return trace?.last === 'HIT' ? 'ATTRNODE' : 'ATTR';
                    return 'ATTRREAD';
                case 'href': case 'src': return absent ? 'URL' : 'NOTFN';
                case 'html': case 'load': case 'innerHTML': case 'outerHTML': return 'HTML';
                case 'remove': return 'REMOVE';
                case 'clone': return 'CLONE';
                case 'querySelector': case 'querySelectorAll': return 'SELECT';
                case 'length': return 'LIST';
                default: return absent ? (/^\d+$/.test(method) ? 'LIST' : 'UNDEF') : 'NOTFN';
            }
        }
        if (/\b(?:URL|URLSearchParams) is not defined\b/.test(text)) return 'URL';
        if (/\b(?:Buffer|TextDecoder|TextEncoder) is not defined\b/.test(text)) return 'BUFFER';
        if (/\b(?:Invalid JSON|JSON\.parse|not valid JSON|in JSON|of JSON input)\b/i.test(text)) return 'JSON';
        if (error instanceof ReferenceError || /\b(?:ReferenceError|is not defined)\b/.test(text)) return 'REF';
        if (error instanceof TypeError || /\bTypeError\b/.test(text)) return 'TYPE';
        if (error instanceof SyntaxError || /\bSyntaxError\b/.test(text)) return 'SYNTAX';
        if (error instanceof RangeError || /\bRangeError\b/.test(text)) return 'RANGE';
        if (error instanceof URIError || /\bURIError\b/.test(text)) return 'URI';
        return 'UPSTREAM';
    }

    function models() {
        const VideoSubclass = classes(subclass);
        return {
            WebApiBase:classes(() => ({webSite:'',uzTag:''})),
            VideoClass:classes(() => ({type_id:'',type_name:'',hasSubclass:false})),
            FilterLabel:classes(() => ({name:'',key:'',id:''})),
            FilterTitle:classes(() => ({name:'',list:[]})), VideoSubclass,
            VideoDetail:classes(() => ({...details(),goSearch:false,panUrls:[]})),
            VodDanMu:classes(() => ({content:'',time:0})),
            RepVideoClassList:reply(() => []),
            RepVideoSubclassList:reply(() => new VideoSubclass()),
            RepVideoList:classes(() => ({error:'',data:[],total:0})),
            RepVideoDetail:reply(() => null),
            RepVideoPlayUrl:classes(() => ({error:'',data:'',urls:[],headers:undefined,sniffer:{},danMu:[]})),
            UZArgs:classes(baseArgs),
            UZSubclassVideoListArgs:classes(() => ({...baseArgs(),mainClassId:'',subclassId:'',filter:[]})),
            ProData:classes(() => ({code:0,error:'',data:null,headers:{},redirects:[]}))
        };
    }

    // This is a view of a parsed HTML tree. It has no browser or document
    // execution context. Untrusted attributes never become node properties.
    function parseHtml(env, html) {
        const cache = new WeakMap();
        function view(node) {
            if (!node) return null;
            if (cache.has(node)) return cache.get(node);
            const item = {
                get tagName() { return node.tag.toUpperCase(); },
                get rawTagName() { return node.tag; },
                get text() { return env.text(node); },
                get textContent() { return env.text(node); },
                get innerText() { return env.text(node); },
                get innerHTML() { return env.inner(node); },
                get outerHTML() { return env.outer(node); },
                get attributes() { return {...node.attrs}; },
                get attrs() { return this.attributes; },
                get attribs() { return this.attributes; },
                get href() { return node.attrs.href; },
                get src() { return node.attrs.src; },
                get parentNode() { return view(node.parent); },
                get data() { return node.data; },
                get nodeType() { return node.type === 'text' ? 3 : node.type === 'comment' ? 8 : node.tag ? 1 : 9; },
                get children() { return env.elements(node).map(view); },
                get childNodes() { return env.contents(node).map(view); },
                get firstChild() { return view(env.contents(node)[0]); },
                get lastChild() { return view(env.contents(node).at(-1)); },
                get nextSibling() { return view(env.adjacent(node,1)); },
                get previousSibling() { return view(env.adjacent(node,-1)); },
                getAttribute(key) { return node.attrs[String(key).toLowerCase()]; },
                hasAttribute(key) { return Object.hasOwn(node.attrs,String(key).toLowerCase()); },
                querySelector(selector) { return view(env.select(node,selector)[0]); },
                querySelectorAll(selector) { return env.select(node,selector).map(view); },
                toString() { return env.outer(node); }
            };
            cache.set(node,item);
            return item;
        }
        return view(env.tree(html));
    }

    function helpers(env) {
        const find = (dict,key) => record(dict) && typeof key === 'string'
            ? Object.keys(dict).find(k => k.toLowerCase() === key.toLowerCase()) ?? null : null;
        return {
            debugLog() {},
            getHostFromURL: url => /^https?:\/\/[^/?#]+/i.exec(valueOf(url))?.[0] ?? null,
            removeTrailingSlash: text => String(text).replace(/\/$/,''),
            getStrByRegexDefault: (pattern,text) => String(text).match(pattern)?.[1] ?? text,
            findIndex: (list,item) => list.indexOf(item),
            findIgnoreCase: find,
            findValueIgnoreCaseInDict: (dict,key) => {
                const found = find(dict,key);
                return found === null ? null : dict[found];
            },
            addValueToDict: (dict,key,value) => {
                Object.defineProperty(dict, find(dict,key) ?? key,
                    {value,enumerable:true,configurable:true,writable:true});
                return dict;
            },
            getStorage: async key => env.getItem(valueOf(record(key) ? key.key : key),''),
            setStorage: async (key,value) => {
                const pair = record(key) ? key : {key,value};
                env.setItem(valueOf(pair.key),pair.value);
            }
        };
    }

    // UZ extensions use Cheerio's (index, element) callbacks and chained
    // .map(...).get(). Keep this view local to UZ: other script protocols
    // rely on ordinary Array.map over the same bounded, inert selector tree.
    function staticHtml(env,deny) {
        // Share the same immutable view across this parser's own nodes.
        // None of the names or getters are supplied by the page. Keep them
        // non-enumerable and out of JSON, including the sibling index.
        const order = Symbol();
        const element = Object.freeze(Object.create(Object.prototype,{
            name:{get() { return this.tag; }},
            type:{get() { return !this.tag ? 'root' : /^(script|style)$/.test(this.tag) ? this.tag : 'tag'; }},
            prev:{get() { return env.elements(this.parent)[this[order]-1] ?? null; }},
            next:{get() { return env.elements(this.parent)[this[order]+1] ?? null; }},
            children:{get() { return env.contents(this); }},
            childNodes:{get() { return env.contents(this); }},
            firstChild:{get() { return env.contents(this)[0] ?? null; }},
            lastChild:{get() { return env.contents(this).at(-1) ?? null; }},
            previousSibling:{get() { return env.adjacent(this,-1); }},
            nextSibling:{get() { return env.adjacent(this,1); }},
            attribs:{get() { return this.attrs; }},
            attributes:{get() { return {...this.attrs}; }},
            getAttribute:{value(key) { return this.attrs[String(key).toLowerCase()]; }},
            hasAttribute:{value(key) { return Object.hasOwn(this.attrs,String(key).toLowerCase()); }},
            href:{get() { return this.attrs.href; }},
            src:{get() { return this.attrs.src; }}
        }));
        function load(html) {
            const root = env.tree(String(html ?? ''),env.elementKey);
            function decorate(node,index) {
                Object.defineProperty(node,order,{value:index});
                Object.setPrototypeOf(node,element);
                env.elements(node).forEach(decorate);
            }
            decorate(root,0);
            function dataValue(value) {
                if (value === 'true') return true;
                if (value === 'false') return false;
                if (value === 'null') return null;
                if (Number.isFinite(Number(value)) && String(Number(value)) === value) return Number(value);
                if (value && value.length <= 16384 && /^[\[{]/.test(value)) {
                    try { return JSON.parse(value); } catch (_) { /* literal attribute */ }
                }
                return value;
            }
            const selected = (list,query) => {
                if (!query) return list;
                if (typeof query === 'function') return list.filter((node,i) => query.call(node,i,node));
                const allowed = new Set(env.select(root,query,list));
                return list.filter(node => allowed.has(node));
            };
            function wrap(list) {
                const arr = Array.from(list);
                env.observe?.(list.length ? 'HIT' : 'MISS');
                const relatives = (get,query) => {
                    const found = new Set();
                    for (const node of list) {
                        const items = get(node);
                        for (const item of Array.isArray(items) ? items : [items]) {
                            if (item) found.add(item);
                            if (found.size >= 1024) break;
                        }
                        if (found.size >= 1024) break;
                    }
                    return wrap(selected(Array.from(found),query));
                };
                const chain = (node,key) => {
                    const result = [];
                    for (let next = node?.[key]; next && next !== root && result.length < 1024; next = next[key])
                        result.push(next);
                    return result;
                };
                Object.assign(arr,{
                    get(i) {
                        if (i === undefined) return list.slice();
                        const value = list.at(i);
                        env.observe?.(!list.length ? 'MISS' : value === undefined ? 'INDEX' : 'HIT');
                        return value;
                    },
                    toArray: () => list.slice(),
                    eq: i => wrap(list.at(i) == null ? [] : [list.at(i)]),
                    first: () => arr.eq(0), last: () => arr.eq(-1),
                    slice: (start,end) => wrap(list.slice(start,end)),
                    each(fn) {
                        for (let i = 0; i < list.length; ++i)
                            if (fn.call(list[i],i,list[i]) === false) break;
                        return arr;
                    },
                    map: fn => wrap(list.flatMap((node,i) => fn.call(node,i,node)).filter(value => value != null)),
                    find: query => relatives(node => env.select(node,query)),
                    children: query => relatives(node => env.elements(node),query),
                    contents: () => relatives(node=>env.contents(node)),
                    parent: query => relatives(node => node.parent,query),
                    parents: query => relatives(node => chain(node,'parent'),query),
                    siblings: query => relatives(node => env.elements(node.parent).filter(child => child !== node),query),
                    prev: query => relatives(node => node.prev,query),
                    next: query => relatives(node => node.next,query),
                    prevAll: query => relatives(node => chain(node,'prev'),query),
                    nextAll: query => relatives(node => chain(node,'next'),query),
                    closest(query) {
                        const matches = new Set(env.select(root,query));
                        return relatives(node => [node,...chain(node,'parent')].find(item => matches.has(item)));
                    },
                    filter: query => wrap(selected(list,query)),
                    is: query => selected(list,query).length > 0,
                    hasClass: name => list.some(node => (node.attrs?.class || '').split(/\s+/).includes(name)),
                    attr(key) {
                        if (arguments.length > 1 || record(key)) return deny('uzUnsupported','DOM');
                        const attrs = list[0]?.attrs;
                        return key == null ? attrs && {...attrs} : attrs?.[String(key).toLowerCase()];
                    },
                    prop(key) {
                        if (arguments.length > 1 || record(key)) return deny('uzUnsupported','DOM');
                        if (!list.length) return undefined;
                        switch (key) {
                            case 'tagName': case 'nodeName': return list[0].tag.toUpperCase();
                            case 'className': return arr.attr('class') || '';
                            case 'innerHTML': return env.inner(list[0]);
                            case 'outerHTML': return env.outer(list[0]);
                            case 'textContent': case 'innerText': return env.text(list[0]);
                            default: return arr.attr(String(key));
                        }
                    },
                    data(key) {
                        if (arguments.length > 1 || record(key)) return deny('uzUnsupported','DOM');
                        if (!list.length) return undefined;
                        if (key != null) return dataValue(arr.attr('data-' + String(key).replace(/[A-Z]/g,c => '-'+c.toLowerCase())));
                        return Object.fromEntries(Object.entries(list[0].attrs)
                            .filter(([name]) => name.startsWith('data-'))
                            .map(([name,value]) => [name.slice(5).replace(/-([a-z])/g,(_,c)=>c.toUpperCase()),dataValue(value)]));
                    },
                    html(...args) { return args.length ? deny('uzUnsupported','DOM') : env.inner(list[0]); },
                    text(...args) { return args.length ? deny('uzUnsupported','DOM') : list.map(env.text).join(''); }
                });
                return arr;
            }
            function select(selector,context) {
                if (typeof selector !== 'string')
                    return wrap(Array.isArray(selector) ? Array.from(selector) : selector ? [selector] : []);
                return context ? select(context).find(selector) : wrap(env.select(root,selector));
            }
            select.root = () => wrap([root]);
            select.html = node => node == null ? env.inner(root) : select(node).get().map(env.outer).join('');
            return select;
        }
        return {load,default:{load}};
    }

    function makeEnvironment(env,deny,resource,notice,trace) {
        const model = models();
        const utils = helpers(env);
        const htmlView = globalThis.lgUzNodes(env,deny,trace);
        htmlView.select = globalThis.lgUzSelect(htmlView,deny);
        if (trace) {
            // Keep only the outcome of the most recent operation. No text,
            // selectors, identifiers, property values or indexes are saved.
            const select = htmlView.select;
            htmlView.observe = last => { trace.last = last; };
            htmlView.tree = (input,mode) => {
                const root = env.tree(input,mode);
                trace.empty = !htmlView.elements(root).length;
                trace.last = '';
                return root;
            };
            htmlView.select = (...args) => {
                const list = select(...args);
                trace.last = list.length ? 'HIT' : 'MISS';
                return list;
            };
        }
        let waiting = false;
        function toast(value,duration) {
            // No script text, identifiers, markup or callbacks leave the
            // isolate. Only a successful foreground page can show a hint.
            const fields = ['message','msg','text','title','content','type','duration','durationMs','position','gravity'];
            if (record(value) && Object.keys(value).some(key => !fields.includes(key)) ||
                duration != null && !['string','number'].includes(typeof duration) || arguments.length > 2)
                return deny('uzUnsupported','TOAST');
            const note = (record(value) ? fields.slice(0,6).map(key => valueOf(value[key])).join(' ')
                : valueOf(value)).trim();
            if (!note || note.length > 2048) return deny('uzUnsupported','TOAST');
            const plain = note.normalize('NFKC').toLowerCase().replace(/\s+/g,'');
            if (/验证|校验|认证|授权|登录|登陆|注册|绑定|扫码|扫描|二维码|密码|口令|密钥|秘钥|权限|无权|会员|付费|购买|解锁|激活|拒绝|封禁|拦截|风控|人机|凭证|令牌|访问受限|禁止访问|captcha|verify|verification|denied|forbidden|login|signin|auth|password|token|cookie|paywall|(?:^|[^\d])40[13](?:$|[^\d])/.test(plain))
                return deny('uzEnvironment','ENV');
            if (/请(?:先|前往)?(?:点击|确认|按下|打开|输入|填写|安装|跳转|切换|重启|更新)|clickhere|confirmto/.test(plain))
                return deny('uzUnsupported','TOAST');
            // req() uses a private suspension to request its missing input.
            // Never treat a catch block observing that suspension as the final
            // provider response. A real error is checked again on replay.
            if (waiting && /^(?:(?:读取|获取|请求|加载|网络|访问)(?:分类|列表|目录|页面|数据)?(?:失败|异常|错误):?)?(?:error:)?get$/.test(plain)) return;
            if (/失败|错误|异常|无效|不可用|无法|不能|超时|过期|已停|停用|停止服务|维护中|失效|不支持|为空|重试|error|failed|failure|disabled|unavailable|unsupported|expired|timeout/.test(plain))
                return deny('uzRejected','TOAST');
            notice();
        }
        const ReqResponseType = {plain:'plain',json:'json',arraybuffer:'arraybuffer',bytes:'bytes',stream:'stream'};
        const req = async (url,opts = {}) => {
            if (trace) trace.last = '';
            const options = opts ?? {};
            const type = options.responseType || '';
            const binary = type === 'arraybuffer' || type === 'bytes';
            const method = String(options.method || 'GET').toUpperCase();
            if (!['GET','HEAD','POST'].includes(method)) return deny('uzUnsupported','METHOD');
            if (!['','plain','json','bytes','arraybuffer'].includes(type) ||
                (options.addressType && options.addressType !== 'any') ||
                options.proxy || options.clientCertificate) return deny('uzUnsupported','OPTIONS');
            let data = options.data;
            if (options.isBinary && Array.isArray(data)) data = new Uint8Array(data);
            const target = resource(valueOf(url));
            let result;
            try {
                result = env.req(target,{method,headers:options.headers,params:options.queryParameters,
                    data,buffer:binary ? 1 : 0,redirect:options.maxRedirects !== 0 && options.followRedirects !== false});
            } catch (error) {
                if (error?.kind === 'get') waiting = true;
                throw error;
            }
            const response = new model.ProData({code:result.code,headers:result.headers,
                data:binary ? result.content.buffer : result.content,
                error:result.ok || result.code >= 300 && result.code < 400 ? '' : 'HTTP ' + result.code,
                redirects:result.url && result.url !== target ? [result.url] : []});
            const mime = utils.findValueIgnoreCaseInDict(result.headers,'content-type') || '';
            if (response.data && (type === 'json' || !type && /\bjson\b/i.test(mime))) {
                try { response.data = JSON.parse(response.data); }
                catch (_) { response.data = null; response.error = 'Invalid JSON'; }
            }
            return response;
        };
        const gated = () => deny('uzEnvironment','ENV');
        return {
            ...model, UZUtils:utils, req, ReqResponseType,
            ReqAddressType:{any:'any',ipv4:'ipv4',ipv6:'ipv6'},
            parse: html => parseHtml(htmlView,html), cheerio:staticHtml(htmlView,deny),
            CryptoJS:env.CryptoJS, console:env.console, atob:env.atob, btoa:env.btoa,
            formatBackData:JSON.stringify, getEnv:gated, setEnv:gated, goToVerify:gated, openWebToBindEnv:gated,
            sendMessage:() => deny('uzUnsupported','MESSAGE'), toast,
            kIsAndroid:true, kIsDesktop:false, kIsIOS:false
        };
    }

    function loadProvider(q,scope,fail) {
        let result;
        if (q.uzVideo === 100) {
            // Kotlin extracted this single name from the digest-pinned JS.
            // Never treat manifest text, URLs or arguments as source code.
            const binding = q.uzBinding;
            if (typeof binding !== 'string' || !/^[a-zA-Z_$][a-zA-Z0-9_$]{0,95}$/.test(binding))
                fail('uzUnsupported','BIND');
            result = 'return ' + binding + ';';
        } else if (q.uzVideo === 101) {
            result = 'return {config:typeof appConfig==="object"?appConfig:null,' +
                operations.map(key => key + ':typeof ' + key + '==="function"?' + key + ':undefined').join(',') + '};';
        } else fail('uzUnsupported','BIND');
        // Only script declarations and the fixed protocol names are evaluated.
        // Lexical const/let declarations need the lookup in the same scope.
        const provider = new Function('scope','with(scope){\n' + q.main + '\n;' + result + '\n}')(scope);
        if (!record(provider)) fail('uzUnsupported','BIND');
        const settings = q.uzVideo === 100 ? provider : provider.config;
        if (record(settings)) {
            if (q.uzHome && settings.webSite !== q.uzHome) settings.webSite = q.uzHome;
            if (settings.uzTag !== q.key) settings.uzTag = q.key;
        }
        return provider;
    }

    const rowKeys = ['list','data','rows','items','records','videos','vod_list','search_list',
        'result','results','content'];
    function extractRows(data,depth) {
        if (Array.isArray(data)) return data;
        if (depth >= 4 || !record(data)) return null;
        for (const key of rowKeys) {
            if (!Object.prototype.hasOwnProperty.call(data,key)) continue;
            const found=extractRows(data[key],depth+1);
            if (found) return found;
        }
        return null;
    }
    function rows(data,fail) {
        const list = extractRows(data,0);
        if (!list) fail('uzFormat','LIST');
        return list;
    }

    // Ignore isolated placeholders without turning a nonempty but malformed
    // provider response into a successful empty page.
    function validRows(data,fail) {
        const source = rows(data,fail);
        const list = source.filter(record);
        if (source.length && !list.length) fail('uzFormat','LIST');
        return list;
    }

    function video(row,fallback,fail,reference) {
        if (!record(row)) fail('uzFormat');
        const item = Object.fromEntries(videoFields.map(k => [k,valueOf(row[k])]));
        item.vod_pic = reference(item.vod_pic);
        if (!item.vod_remarks) item.vod_remarks = item.topRightRemarks;
        item.vod_score = valueOf(row.vod_score) || item.vod_douban_score;
        if (active(row.goSearch)) {
            if (fallback && item.vod_id && item.vod_id !== fallback) fail('uzFormat');
            // No command, player data, provider ID or arbitrary search target.
            // The phone derives a display key only for a trusted local UZ site.
            return {uzGoSearch:true,vod_name:item.vod_name,vod_pic:item.vod_pic,vod_year:item.vod_year,
                vod_area:item.vod_area,vod_director:item.vod_director,vod_remarks:item.vod_remarks};
        }
        if (!item.vod_id) item.vod_id = fallback;
        for (const key of ['vod_play_from','vod_play_url','vod_play_list'])
            if (Array.isArray(row[key]) && row[key].length) item[key] = row[key];
        if (fallback && row.panUrls?.length) {
            // Shares are never direct media. Only the phone's official URL
            // parser may create a share entry, after a detail was requested.
            item.uzPanUrls = rows(row.panUrls,fail).slice(0,128)
                .map(entry => valueOf(record(entry) ? entry.url : entry))
                .filter(url => url.length && url.length <= 8192);
        }
        return item;
    }

    function listPage(response,page,fail,reference) {
        const list = validRows(response.data,fail).map(item => video(item,'',fail,reference));
        const result = {list,page};
        for (const field of ['total','limit','pagecount','pageSize']) {
            const n = Number(response[field]);
            if (Number.isSafeInteger(n) && n > 0) result[field] = n;
        }
        // A declared total with no page size still tells us when page 1
        // is complete. Do not invent a provider total or a last-page size.
        if (page === 1 && list.length && result.total && !result.limit && !result.pageSize)
            result.limit = list.length;
        return result;
    }

    function classPage(response,provider,fail) {
        const categories = [], seen = new Set();
        const simpleOnly = typeof provider.getVideoList === 'function' &&
            typeof provider.getSubclassList !== 'function' && typeof provider.getSubclassVideoList !== 'function';
        const source = rows(response.data,fail), items = source.filter(record);
        if (source.length && !items.length) fail('uzFormat','LIST');
        for (const item of items) {
            const id = valueOf(item?.type_id), name = valueOf(item?.type_name);
            if (!name || !id || id.length > 8187 || /[\x00-\x1f\x7f]/.test(id)) continue;
            const key = (!simpleOnly && active(item.hasSubclass) ? 'uz.s:' : 'uz.c:') + id;
            if (seen.has(key)) continue;
            seen.add(key);
            categories.push({type_id:key,type_name:name});
        }
        if (source.length && !categories.length) fail('uzFormat','CLASS');
        return {class:categories,list:[]};
    }

    // Recreate the actual label objects from the selected class response.
    // Never accept an arbitrary value or executable object from the caller.
    function filtersFor(data,filters,args,fail) {
        if (!record(data)) fail('uzFormat');
        const groups = [];
        const requested = new Set(Object.keys(filters));
        const choose = (key,name,options,sub) => {
            if (groups.length >= 32 || !name) fail('uzFormat');
            const selection = filters[key] ?? '';
            requested.delete(key);
            let picked = null;
            const used = new Set();
            const value = [];
            for (const item of options) {
                if (!record(item)) continue;
                const n = valueOf(sub ? item.type_name : item.name);
                const id = valueOf(sub ? item.type_id : item.id);
                const field = sub ? '' : valueOf(item.key);
                // A blank value is the default in the existing filter UI.
                // Explicit choices are stable across a reordering of options.
                const signature = JSON.stringify([field,id || n]);
                if (!n || used.has(signature) || signature.length > 2048) continue;
                used.add(signature);
                const v = value.length === 0 ? '' : signature;
                if (v === selection || signature === selection) picked = item;
                value.push({n,v});
            }
            if (!value.length) fail('uzFormat');
            if (!picked) fail('uzFilter');
            groups.push({key,name,value});
            return picked;
        };
        const children = rows(data.class ?? [],fail);
        if (children.length) args.subclassId = valueOf(choose('uzSub','分类',children,true).type_id);
        for (const [index,group] of rows(data.filter ?? [],fail).entries()) {
            const options = rows(group?.list,fail);
            if (options.length) args.filter.push(choose('uzF'+index,valueOf(group.name),options,false));
        }
        if (requested.size) fail('uzFilter');
        return groups;
    }

    // A request for one static player page is not a media URL. Never execute
    // provider-supplied expressions, combine audio tracks or infer a page
    // from arbitrary data. The host checks the origin and grant independently.
    function staticPage(response,entries,direct,sniff,reference,fail) {
        const reject = issue => fail('uzUnsupported',issue);
        const empty = value => value == null || record(value) && !Object.keys(value).length;
        const unset = value => value == null || value === '';
        const only = (object,names) => Object.keys(object).every(key => names.includes(key));
        // UZ supplies two different defaults (seconds). The host's single
        // 7-second attempt stays within both budgets and never runs a retry.
        const defaults = (options,seconds) =>
            (options.timeOut == null || options.timeOut === seconds) &&
            (options.retry == null || options.retry === 0 || options.retry === 1);
        // Only a browser identification for the page itself. The host must
        // independently recognize the complete platform and product grammar.
        let agent;
        const browser = value => {
            if (unset(value)) return true;
            if (typeof value !== 'string' || value.length > 256 || !value.startsWith('Mozilla/5.0 (') ||
                /[^a-zA-Z0-9 .,;():/_-]/.test(value) || agent && agent !== value) return false;
            agent = value;
            return true;
        };
        if (!empty(response.headers)) return reject('SNIFFHEADER');
        const urlList = rows(response.urls ?? [],fail);
        if (urlList.length !== entries.length || entries.length > 1) return reject('SNIFFMULTI');
        if (!only(response,['error','data','urls','headers','sniffer','danMu']) ||
            response.sniffer != null && !record(response.sniffer) ||
            response.danMu != null && (!Array.isArray(response.danMu) || response.danMu.length) ||
            response.data != null && typeof response.data !== 'string') return reject('SNIFFOPTIONS');
        const declared = sniff ? response.sniffer : undefined;
        if (declared) {
            if (!empty(declared.headers)) return reject('SNIFFHEADER');
            if (!browser(declared.ua)) return reject('SNIFFUA');
            if (declared.script || declared.js || declared.regex || declared.regExp) return reject('SNIFFSCRIPT');
            if (!only(declared,['url','ua','timeOut','retry']) || !defaults(declared,30))
                return reject('SNIFFOPTIONS');
        }
        if (declared && typeof declared.url !== 'string') return reject('SNIFFPAGE');
        const page = declared ? reference(valueOf(declared.url)) : entries[0]?.url;
        if (!page || page.length > 8192 || !/^https?:\/\/[^/]/i.test(page) || direct && direct !== page) return reject('SNIFFPAGE');
        if (entries.length) {
            const {row,url,requires} = entries[0];
            if (!empty(row.headers)) return reject('SNIFFHEADER');
            if (!browser(row.snifferUA)) return reject('SNIFFUA');
            if (!unset(row.audioUrl)) return reject('AUDIO');
            if (url !== page || !declared && requires !== 'SNIFF' ||
                !unset(row.subtitleUrl) || !unset(row.platformUrl) || !defaults(row,12) ||
                !only(row,['url','name','priority','headers','isSniffer','audioUrl','subtitleUrl','platformUrl',
                    'snifferUA','timeOut','retry'])) return reject('SNIFFOPTIONS');
        }
        return agent ? {url:page,ua:agent} : page;
    }

    function playable(response,fail,reference,pageAllowed) {
        const common = record(response.headers) ? response.headers : {};
        const list = [], seen = new Set();
        const direct = reference(valueOf(response.data));
        const sniff = record(response.sniffer) && !!Object.keys(response.sniffer).length;
        const entries = rows(response.urls ?? [],fail).map(entry => typeof entry === 'string' ? {url:entry} : entry)
            .filter(record).map(row => ({row,url:reference(valueOf(row.url)),priority:Number(row.priority) || 0,
                requires:active(row.isSniffer) ? 'SNIFF' : valueOf(row.audioUrl) ? 'AUDIO' : ''}));
        entries.sort((a,b) => b.priority - a.priority);
        // A URL repeated without its audio/sniffer fields is not an
        // independent direct stream. Keep unrelated renditions available.
        const key = url => url.split('#',1)[0].replace(/^https?:\/\/[^/?#]+/i,host => host.toLowerCase());
        const blocked = new Set();
        let extra = sniff ? 'SNIFF' : '';
        if (sniff) {
            blocked.add(key(direct));
            blocked.add(key(reference(valueOf(response.sniffer.url))));
        }
        for (const {url,requires} of entries) if (requires) {
            blocked.add(key(url));
            extra ||= requires;
        }
        const allowed = url => /^https?:\/\/[^/]/i.test(url) && !seen.has(url) && !blocked.has(key(url));
        for (const {row,url} of entries) {
            if (!allowed(url)) continue;
            seen.add(url);
            list.push({name:valueOf(row.name),url,headers:{...common,...(record(row.headers) ? row.headers : {})}});
        }
        if (allowed(direct)) list.push({url:direct,headers:common});
        if (!list.length && extra === 'SNIFF') {
            if (!pageAllowed) fail('uzUnsupported','SNIFFORIGIN');
            const page = staticPage(response,entries,direct,sniff,reference,fail);
            if (page) return {uzStaticPage:page};
        }
        if (!list.length) fail(extra ? 'uzUnsupported' : 'uzPlayer',extra || 'PLAYER');
        return {parse:0,url:list,headers:common};
    }

    globalThis.lgUzVideo = async function(q,env,fail) {
        let denied, advisory = false;
        function deny(kind,issue) {
            denied ??= {kind,issue};
            fail(denied.kind,denied.issue,true);
        }
        function notice() {
            if (q.op !== 'home' && q.op !== 'category') deny('uzUnsupported','TOAST');
            advisory = true;
        }
        function pageResult(data) {
            if (advisory) {
                if (!data.list?.length && !data.class?.length) fail('uzRejected','TOAST');
                data.uzNotice = true;
            }
            return data;
        }
        let home = valueOf(q.uzHome);
        const resource = value => {
            if (denied) deny();
            return home && /^(?:\/|\.{1,2}\/|\?|[\w.-]+\/)/.test(value) ? env.urljoin(home,value) : value;
        };
        const trace = q._uzDiagnostic === true ? {last:'',empty:false} : null;
        const scope = makeEnvironment(env,deny,resource,notice,trace);
        function report(error) {
            if (!q._uzDiagnostic || error?.kind) throw error;
            const kind = error instanceof ReferenceError ? 'reference' : error instanceof SyntaxError ? 'syntax' :
                error instanceof TypeError ? 'type' : error instanceof RangeError ? 'range' : 'error';
            fail(kind,issueOf(error,trace));
        }
        let provider;
        try { provider = loadProvider(q,scope,fail); }
        catch (error) { report(error); }
        // Resolve explicit path references only in URL fields. Category,
        // item and episode IDs are opaque and must reach the provider intact.
        const config = q.uzVideo === 100 ? provider : provider.config;
        home ||= valueOf(config?.webSite);
        const reference = value => home && /^(?:\/|\.{1,2}\/)/.test(value) ? env.urljoin(home,value) : value;
        const invoke = async (key,args) => {
            if (trace) trace.last = '';
            if (denied) deny();
            if (typeof provider[key] !== 'function') fail('missing');
            let result;
            try { result = await provider[key](args); }
            catch (error) { report(error); }
            finally { if (denied) deny(); }
            if (typeof result === 'string') {
                try { result = JSON.parse(result); }
                catch (_) { fail('uzFormat','JSON'); }
            }
            if (Array.isArray(result) && ['getClassList','getVideoList','getSubclassVideoList','searchVideo'].includes(key))
                return {data:result};
            if (!record(result)) fail('uzFormat');
            if (result.error && String(result.error).trim()) fail('uzRejected',trace ? issueOf(result.error,trace) : null);
            return result;
        };
        const page = Math.max(1,Number(q.page) || 1), value = valueOf(q.value);
        const args = new scope.UZArgs({page,url:value});
        switch (q.op) {
            case 'home':
                args.url = home;
                return pageResult(classPage(await invoke('getClassList',args),provider,fail));
            case 'category': {
                const fields = record(q.filters) ? q.filters : {};
                if (!/^uz\.[sc]:./.test(value)) fail('uzFormat');
                args.url = value.slice(5);
                if (value.startsWith('uz.c:')) {
                    if (Object.keys(fields).length) fail('uzFilter');
                    return pageResult(listPage(await invoke('getVideoList',args),page,fail,reference));
                }
                const id = args.url;
                const sub = await invoke('getSubclassList',args);
                const selected = new scope.UZSubclassVideoListArgs({url:id,page,mainClassId:id});
                const filters = filtersFor(sub.data,fields,selected,fail);
                const result = listPage(await invoke('getSubclassVideoList',selected),page,fail,reference);
                return pageResult({...result,filters:{[value]:filters}});
            }
            case 'search':
                args.url = '';
                args.searchWord = value;
                return listPage(await invoke('searchVideo',args),page,fail,reference);
            case 'detail': {
                const result = await invoke('getVideoDetail',args);
                return {list:[video(result.data,value,fail,reference)]};
            }
            case 'player':
                args.url = valueOf(q.id) || value;
                args.flag = valueOf(q.flag);
                return playable(await invoke('getVideoPlayUrl',args),fail,reference,q._uzPage === true);
            default: fail('method');
        }
    };
})();
''
