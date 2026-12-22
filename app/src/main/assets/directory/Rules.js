/* Declarative drpy directory adapter. The host owns transport, credentials,
 * media validation and all network / memory limits. */
globalThis.lgRules = async function(rule,q,env,fail,bindings) {
    const host = String(rule.host || '').replace(/\/$/,'');
    const absolute = value => env.urljoin(host+'/',String(value||''));
    const classes = Array.isArray(rule.classes) ? rule.classes.slice() : [];
    const headers = {...(rule.header||{}),...(rule.headers||{})};
    const uaHeader = Object.keys(headers).find(key => key.toLowerCase()==='user-agent');
    if (uaHeader && typeof headers[uaHeader]==='string') {
        const wanted = headers[uaHeader].toLowerCase();
        const uaKey = Object.keys(env).find(key => {
            const lower = key.toLowerCase();
            return (lower==='ua' || lower.endsWith('_ua')) && lower===wanted;
        });
        if (uaKey && typeof env[uaKey]==='string') headers[uaHeader]=env[uaKey];
    }
    const searchMethod=q.op==='search' && String(rule.searchUrl||'').match(/;(postjson|post)\s*$/i)?.[1]?.toLowerCase();
    const get = url => env.request(url,requestOptions({},url));
    function requestOptions(options, url) {
        const h = {...headers};
        for (const [name,value] of Object.entries(options.headers || options.header || {})) {
            const old=Object.keys(h).find(key=>key.toLowerCase()===name.toLowerCase());
            if (old && old!==name) delete h[old];
            h[name]=value;
        }
        if (!Object.keys(h).some(key=>key.toLowerCase()==='referer')) {
            const origin=/https?:\/\/[^/?#\s]+/i.exec(String(url || ''));
            if (origin) h['Referer']=origin[0]+'/';
        }
        // A string body is already encoded. Keep it byte-for-byte, and
        // supply the declared form type only when the provider omitted it.
        if (searchMethod && String(options.method).toUpperCase()==='POST' && options.json==null &&
            !Object.keys(h).some(key=>key.toLowerCase()==='content-type')) {
            h['Content-Type']=searchMethod==='postjson'?'application/json':'application/x-www-form-urlencoded';
        }
        return {...options,headers:h};
    }
    const post = (url,data,extraHeaders) => env.request(url,requestOptions({method:'POST',data,headers:extraHeaders},url));
    const parse = s => typeof s === 'string' ? JSON.parse(s || '{}') : s || {};
    const defaults=q.op==='category' ? rule.filter_def?.[q.value] : null;
    const filters={...(defaults && typeof defaults==='object' ? defaults : {}),...q.filters};
    function makeUrl(template,key) {
        let url=String(template||'');
        if (searchMethod) url=url.replace(/;(postjson|post)\s*$/i,'');
        let payload='';
        if (searchMethod==='postjson' && url.includes('#')) {
            const boundary=url.indexOf('#');
            const quoted=JSON.stringify(String(key)).slice(1,-1);
            const data=url.slice(boundary+1).replace(/fypage|\*\*|\b\w*KEY\w*\b/g,
                token=>token==='fypage'?String(q.page):quoted);
            const value=JSON.parse(data);
            if (!value || typeof value!=='object') fail('rule');
            payload='#'+JSON.stringify(value);
            url=url.slice(0,boundary);
        }
        const section=url.match(/\[([^\]]+)\]$/);
        if(section) url=q.page===1?section[1]:url.slice(0,-section[0].length);
        // Expand templates before substituting input. Keywords and selected
        // filter values are data and must never become expressions themselves.
        url=url.replace(/fyfilter/g,()=>String(rule.filter_url||''));
        const page=Number.isSafeInteger(q.page) && q.page>0 ? q.page : 1;
        // Only the bounded, conventional page-offset forms. Avoid eval and
        // leave unrelated parentheses and signed URL components intact.
        url=url.replace(/\(\s*\(\s*fypage\s*-\s*1\s*\)\s*\*\s*(\d{1,6})\s*\)|\(\s*fypage\s*-\s*1\s*\)\s*\*\s*(\d{1,6})|\(\s*fypage\s*-\s*1\s*\)/g,
            (_,a,b)=>String((page-1)*Number(a||b||1)));
        url=url.replace(/fyclass|fyid|fypage|\*\*|\b\w*KEY\w*\b|\{\{\s*fl\.(\w+)(?:\s*(?:\|\||or)\s*['"]?([^'"}]*)['"]?)?\s*\}\}/g,
            (token,k,d)=>{
                if(k) {
                    const value=Object.prototype.hasOwnProperty.call(filters,k)?filters[k]:null;
                    return value==null || value==='' ? d??'' : String(value);
                }
                if(token==='fypage') return String(page);
                if(token==='fyclass'||token==='fyid') return key;
                return encodeURIComponent(key);
            });
        return absolute(url)+payload;
    }
    if(rule.class_name && rule.class_url) {
        const values=String(rule.class_url).split('&');
        String(rule.class_name).split('&').forEach((name,i)=>{
            if (name && values[i]) classes.push({type_name:name,type_id:values[i]});
        });
    }
    async function evaluate(script, input, html, variable, player=false) {
        let answer;
        const mergeHeaders = (opts, url) => {
            if (!opts || typeof opts !== 'object') return requestOptions({}, url);
            return requestOptions(opts, url);
        };
        const isPostOpts = v => v && typeof v === 'object' && !Array.isArray(v) &&
            ('body' in v || 'headers' in v || 'header' in v || 'method' in v || 'data' in v || 'json' in v);
        const local=Object.assign(typeof script==='function' && bindings || {},env,
            {rule,input,html,HOST:host,MY_HOME:host,MY_URL:input,MY_PAGE:q.page,MY_CATE:q.value,
            MY_FL:filters,KEY:q.value, VOD:{vod_id:q.value},VODS:[],TABS:[],LISTS:[],
            fetch_params:{headers},rule_fetch_params:{headers},
            request:(url,options)=>env.request(url,mergeHeaders(options,url)),
            fetch:(url,options)=>env.request(url,mergeHeaders(options,url)),
            post:(url,data,extra)=>extra === undefined && isPostOpts(data)
                ? env.request(url, mergeHeaders({ ...data, method:'POST' },url))
                : post(url,data,extra),
            setResult:rows=>{ answer=rows;return rows; },
            setResult2:rows=>{ answer=rows;return rows; }});
        const initial=local[variable];
        function finish(result) {
            if (answer!==undefined) return answer;
            // A lazy rule can assign input instead of returning a value. Do not
            // substitute the room page when the rule returned an auth message.
            if (player && local.input!==input && (result===undefined || result===initial)) return local.input;
            return result===undefined ? local[variable] : result;
        }
        if(typeof script==='function') return finish(await script.call(local,input));
        let body=String(script).replace(/^\s*js:/,'');
        // A formatter in some live rules inserts spaces around the capture
        // and '+' operator. Limit recovery to the leading room assignment on
        // a numeric URL. Do not globally edit literals or retry a script.
        if (player && /^https?:\/\/[^/?#\s]+\/\d+\/?(?:[?#]\S*)?$/i.test(input)) {
            const room = String.raw`input.match(/\/ (\d + ) /`;
            const at = body.indexOf(room);
            if (at>=0 && at<=256 && /^\s*(?:(?:(?:var|let|const)\s+)?[\w$]+\s*=\s*)?$/.test(body.slice(0,at))
                && /^\s*\)\s*\[\s*1\s*\]/.test(body.slice(at+room.length))) {
                body = body.replace(room, String.raw`input.match(/\/(\d+)/`);
            }
        }
        let expr;
        try { expr=new Function('__local','with(__local){return ('+body+');}'); }
        catch (err) { if (!(err instanceof SyntaxError)) throw err; }
        // Compile the statement form only when this was not an expression.
        // Never execute a network call twice to guess the shape of its result.
        if(expr) return finish(await expr.call(local,local));
        const fn=new Function('__local','with(__local){'+body+'\n;return '+variable+';}');
        return finish(await fn.call(local,local));
    }
    function row(item) {
        return {vod_id:String(item.vod_id??item.url??item.id??''),vod_name:item.vod_name||item.title||item.name||'',
            vod_pic:item.vod_pic||item.pic_url||item.pic||item.img||'',vod_remarks:item.vod_remarks||item.desc||item.remarks||'',
            vod_content:item.vod_content||item.content||item.vod_blurb||'',
            vod_tag:item.vod_tag, vod_year:item.vod_year, vod_area:item.vod_area, vod_class:item.vod_class,
            vod_actor:item.vod_actor, vod_director:item.vod_director, vod_score:item.vod_score,
            vod_pic_slide:item.vod_pic_slide, type_name:item.type_name,
            vod_play_list:item.vod_play_list,vod_play_from:item.vod_play_from||'',vod_play_url:item.vod_play_url||''};
    }
    const js=s=>typeof s==='function'||typeof s==='string' && s.trim().startsWith('js:');
    function extract(raw,key) {
        for (const branch of String(key || '').split('||')) {
            const val = branch.trim().replace(/^\$\.?|^\./,'').split('.').filter(Boolean)
                .reduce((value,k)=>value?.[k],raw);
            if (val !== undefined && val !== null && val !== '') return val;
        }
        return '';
    }
    async function cards(spec,url) {
        if(!spec || !url && !js(spec)) return [];
        if(spec==='*') spec=rule.一级;
        if(js(spec)) {
            const result=parse(await evaluate(spec,url,'','VODS'));
            return (Array.isArray(result)?result:result?.list||[]).map(row);
        }
        if(Array.isArray(spec))spec=spec.join('');
        const keys=String(spec).split(';'), selector=keys.shift();
        let raw;
        if (q.op==='search' && (searchMethod || rule.searchPost || rule.method==='POST')) {
            const split=searchMethod ? url.indexOf('#') : -1;
            const data=split<0 ? rule.searchData||rule.post||'' : url.slice(split+1);
            if (split>=0) url=url.slice(0,split);
            raw=post(url,data);
        } else raw=get(url);
        let values, field;
        if(selector.startsWith('json:')) {
            values=extract(JSON.parse(raw),selector.slice(5));
            field=(item,k)=>extract(item,k);
        } else {
            values=env.pdfa(raw,selector);
            field=(item,k)=>env.pdfh(item,k);
        }
        if(!Array.isArray(values))fail('rule');
        return values.slice(0,200).map(item=>{
            const value=i=>keys[i]?field(item,keys[i]==='*'?String(rule.一级||'').split(';')[i+1]:keys[i]):'';
            const id=String(value(3)||'');
            return {vod_name:value(0),vod_pic:env.urljoin(url,value(1)),vod_remarks:value(2),
                vod_id:rule.detailUrl?id:env.urljoin(url,id),vod_content:value(4)};
        }).filter(v=>v.vod_id && v.vod_name);
    }
    if(q.op==='home') {
        if(!classes.length && rule.class_parse) {
            const [selector,name,id,pattern]=String(rule.class_parse).split(';');
            for(const item of env.pdfa(get(absolute(rule.homeUrl||'/')),selector)) {
                const text=env.pdfh(item,id);
                const key=pattern?text.match(new RegExp(pattern))?.[1]:text;
                if(key)classes.push({type_name:env.pdfh(item,name),type_id:key});
            }
        }
        let list=[];
        if (rule.推荐) {
            try { list = await cards(rule.推荐, absolute(rule.homeUrl || '/')); }
            catch (err) {
                if (err && err.kind === 'get') throw err;
                if (!classes.length) throw err;
            }
        }
        if(!classes.length && !list.length)fail('rule');
        return {class:classes,filters:rule.filter||{},list};
    }
    if(q.op==='category'||q.op==='search') {
        const search=q.op==='search', path=search?rule.searchUrl:rule.url;
        const spec=search?rule.搜索:rule.一级;
        if(!spec || !path && !js(spec))fail('missing');
        const list=await cards(spec,makeUrl(path,q.value));
        return {list,page:q.page,pagecount:list.length?q.page+1:q.page};
    }
    function normalizePlay(value) {
        if (value == null) return {};
        if (typeof value === 'string') {
            const text=value.trim();
            if (text.startsWith('{') || text.startsWith('[')) return parse(text);
            if (/^(?:https?|proxy|rtsp):\/\//i.test(text)) return {parse:0,url:text};
            return {parse:1,url:text};
        }
        // Preserve per-quality names, addresses and headers for the native parser.
        if (Array.isArray(value)) return {parse:0,url:value};
        if (typeof value === 'object') {
            const url=value.url||value.playUrl||value.play_url||value.播放地址||value.地址||value.src;
            if (url) return {...value,url,parse:value.parse??value.jx??0};
            return value;
        }
        return {};
    }
    if(q.op==='live') {
        const live=rule.live||rule.liveContent||rule.直播;
        if(js(live)) return await evaluate(live,q.value||rule.homeUrl||host,'','LIVE');
        if(typeof live==='string' && /^(?:https?|proxy):\/\//i.test(live)) return live;
        fail(live?'rule':'missing');
    }
    if(q.op==='proxy') {
        const handler=rule.proxy||rule.proxyLocal;
        if(!handler) fail('missing');
        let result;
        if(typeof handler==='function') result=await handler(q.params||{});
        else if(js(handler)) result=await evaluate(handler,JSON.stringify(q.params||{}),'','PROXY');
        else if(typeof handler==='object') result=handler;
        else fail('rule');
        if(Array.isArray(result)||typeof result==='string') return result;
        return result||{};
    }
    const playSpec=rule.playerContent||rule.播放||rule.三级||rule.play;
    const lazySpec=js(rule.lazy)?rule.lazy:null;
    if(q.op==='player') {
        const input=String(q.id||q.value||'');
        let html='';
        if(playSpec || lazySpec) {
            let result;
            if(lazySpec) result=await evaluate(lazySpec,input,'','VOD',true);
            else if(js(playSpec)) result=await evaluate(playSpec,input,'','VOD',true);
            else if(typeof playSpec==='string' || Array.isArray(playSpec)) {
                if(/^(?:https?|proxy):\/\//i.test(input)) html=get(input);
                const nested=rule.播放||rule.三级;
                const spec=typeof nested==='object'&&!Array.isArray(nested)?nested:{};
                const urlSpec=typeof playSpec==='string'?playSpec.split(';')[0]:'';
                const value=urlSpec && html ? env.pdfh(html,urlSpec) : '';
                const relative=value && !/^(?:https?|proxy|rtsp):\/\//i.test(value) ? env.urljoin(input,value):value;
                result={url:relative,parse:(spec.parse??rule.免嗅)==='1'?0:0,header:spec.header||rule.header||headers};
            } else if(typeof playSpec==='object') {
                const page=input?get(input):'';
                html=page;
                const url=rule.播放地址?env.pdfh(page,rule.播放地址):(playSpec.url?env.pdfh(page,playSpec.url):'');
                const urlValue=url && /^(?:https?|proxy|rtsp):\/\//i.test(url)?url:env.urljoin(input,url);
                result={url:urlValue,parse:(playSpec.parse??playSpec.jx??0),header:playSpec.header||rule.header||headers};
            } else result={};
            const normalized=normalizePlay(result);
            if(['url','urls','parse','type','msg','message','action','error','code','data','result']
                .some(key=>Object.prototype.hasOwnProperty.call(normalized,key))) return normalized;
        }
        if(/\.(?:m3u8|mp4|flv|mpd|mkv)(?:[?#]|$)/i.test(input)) return {parse:0,url:input,header:headers};
        if(/^(?:https?|proxy):\/\//i.test(input)) return {parse:1,url:input,header:headers};
        fail('missing');
    }
    if(q.op!=='detail')fail('method');
    const url=rule.detailUrl?makeUrl(rule.detailUrl,q.value):absolute(q.value);
    const spec=rule.二级;
    if(js(spec)) {
        const vod=parse(await evaluate(spec,url,'','VOD'));
        return {list:[{...vod,vod_id:q.value}]};
    }
    if(spec==='*') {
        const direct=/^https?:\/\/.+\.(?:m3u8|mp4|flv|mpd|mkv)(?:[?#]|$)/i.test(url);
        // A numeric room may also have an explicit page template. Without
        // that declaration an opaque ID alone is not evidence of a URL.
        const page=/^https?:\/\//i.test(String(q.value));
        const room=/^\d{1,32}$/.test(String(q.value)) && /fyid/.test(String(rule.detailUrl||'').split(';')[0]) &&
            /^https?:\/\/[^/?#]+[/?]/i.test(url);
        if(!direct && !lazySpec && !js(playSpec) && !page && !room) fail('rule');
        // A wildcard explicitly delegates a card to the player. Keep opaque
        // IDs (including '#' and '$') intact instead of serializing a playlist.
        const id=(page || lazySpec || js(playSpec)) && !rule.detailUrl ? String(q.value) : url;
        if(!id || id.length>8192 || /[\u0000-\u001f]/.test(id)) fail('rule');
        return {list:[{vod_id:q.value, vod_play_list:[{
            from:direct?'直连':'播放', urls:[{name:'正片',url:id}]
        }]}]};
    }
    if(!spec || typeof spec!=='object')fail('rule');
    const raw=get(url), read=key=>env.pdfh(raw,key);
    const groups=[], sources=[];
    const names=js(spec.tabs)?await evaluate(spec.tabs,url,raw,'TABS'):
        env.pdfa(raw,spec.tabs || '').map(item=>env.pdfh(item,spec.tab_text||'Text'));
    const lists=js(spec.lists)?await evaluate(spec.lists,url,raw,'LISTS'):null;
    for(let i=0;i<Math.min(64,Math.max(1,names.length,lists?.length||0));i++) {
        const episodes=lists?lists[i]||[]:env.pdfa(raw,String(spec.lists||'').replace(/#id/g,String(i))).map(item=>{
            const link=env.pd(item,spec.list_url||'a&&href',url);
            const name=env.pdfh(item,spec.list_text||'a&&Text')||'正片';
            return link?name.replace(/[#$]/g,' ')+'$'+link:'';
        }).filter(Boolean);
        if (episodes.length) { sources.push(names[i]||'线路 '+(i+1)); groups.push(episodes.join('#')); }
    }
    const title=read(String(spec.title||'').split(';')[0]);
    if (!title) fail('rule');
    return {list:[{vod_id:q.value,vod_name:title,vod_pic:env.urljoin(url,read(spec.img)),
        vod_content:read(spec.content),vod_play_from:sources.join('$$$'),vod_play_url:groups.join('$$$')}]};
};
''
