/* Declarative drpy catalog operations. Media-player, proxy, session and sniff
 * hooks are deliberately outside the directory API. */
globalThis.lgRules = async function(rule,q,env,fail) {
    const host = String(rule.host || '').replace(/\/$/,'');
    const absolute = value => env.urljoin(host+'/',String(value||''));
    const classes = Array.isArray(rule.classes) ? rule.classes.slice() : [];
    const headers = {...(rule.header||{}),...(rule.headers||{})};
    if (typeof headers['User-Agent']==='string') headers['User-Agent']=env[headers['User-Agent']]||headers['User-Agent'];
    const get = url => env.request(url,{headers});
    const post = (url,data,extraHeaders) => env.post(url,data,{...headers,...(extraHeaders||{})});
    const parse = s => typeof s === 'string' ? JSON.parse(s || '{}') : s || {};
    function makeUrl(template,key) {
        let url=String(template||'').split(';')[0];
        const section=url.match(/\[([^\]]+)\]$/);
        if(section) url=q.page===1?section[1]:url.slice(0,-section[0].length);
        url=url.replace(/fyclass/g,()=>key).replace(/fypage/g,String(q.page)).replace(/fyid/g,()=>key)
            .replace(/\*\*/g,()=>encodeURIComponent(key))
            .replace(/\b(?:\w*KEY\w*|wdKEY)\b/g,()=>encodeURIComponent(key))
            .replace(/\{\{\s*fl\.(\w+)(?:\s*\|\|\s*['"]?([^'"}]*)['"]?)?\s*\}\}/g,(_,k,d)=>q.filters[k]??d??'');
        return absolute(url);
    }
    if(rule.class_name && rule.class_url) {
        const values=String(rule.class_url).split('&');
        String(rule.class_name).split('&').forEach((name,i)=>{
            if (name && values[i]) classes.push({type_name:name,type_id:values[i]});
        });
    }
    function evaluate(script, input, html, variable) {
        let answer;
        const mergeHeaders = opts => {
            if (!opts || typeof opts !== 'object') return { headers };
            const h = { ...headers, ...(opts.headers || opts.header || {}) };
            return { ...opts, headers: h };
        };
        const isPostOpts = v => v && typeof v === 'object' && !Array.isArray(v) &&
            ('body' in v || 'headers' in v || 'header' in v || 'method' in v || 'data' in v || 'json' in v);
        const local={...env, rule,input,html,HOST:host,MY_HOME:host,MY_URL:input,MY_PAGE:q.page,MY_CATE:q.value,
            MY_FL:q.filters,KEY:q.value, VOD:{vod_id:q.value},VODS:[],TABS:[],LISTS:[],
            fetch_params:{headers},rule_fetch_params:{headers},
            request:(url,options)=>env.request(url,mergeHeaders(options)),
            fetch:(url,options)=>env.request(url,mergeHeaders(options)),
            post:(url,data,extra)=>extra === undefined && isPostOpts(data)
                ? env.request(url, mergeHeaders({ method: 'POST', ...data }))
                : env.post(url, data, { ...headers, ...(extra || {}) }),
            setResult:rows=>{ answer=rows;return rows; },
            setResult2:rows=>{ answer=rows;return rows; }};
        if(typeof script==='function') {
            const value=script.call(local,...Object.values(local));
            return answer!==undefined?answer:value;
        }
        const body=String(script).replace(/^\s*js:/,'');
        try {
            const expr=new Function('__local','with(__local){return ('+body+');}');
            const value=expr.call(local,local);
            if(answer!==undefined) return answer;
            if(value!==undefined) return value;
        } catch (err) {
            if (err && err.kind) throw err;
        }
        const fn=new Function('__local','with(__local){'+body+'\n;return '+variable+';}');
        const result=fn.call(local,local);
        return answer !== undefined ? answer : (result || local[variable]);
    }
    function row(item) {
        return {vod_id:String(item.vod_id??item.url??item.id??''),vod_name:item.vod_name||item.title||item.name||'',
            vod_pic:item.vod_pic||item.pic_url||item.pic||item.img||'',vod_remarks:item.vod_remarks||item.desc||item.remarks||'',
            vod_content:item.vod_content||item.content||'',vod_play_from:item.vod_play_from||'',vod_play_url:item.vod_play_url||''};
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
        const raw=q.op==='search' && (rule.searchPost || rule.method==='POST') ? post(url,rule.searchData||rule.post||'') : get(url);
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
        if (Array.isArray(value)) {
            for (const item of value) {
                if (item && typeof item === 'object' && item.url) return normalizePlay(item);
                if (typeof item === 'string' && /^(?:https?|proxy):\/\//i.test(item)) return {parse:0,url:item};
            }
            return {};
        }
        if (typeof value === 'object') {
            const url=value.url||value.playUrl||value.play_url||value.播放地址||value.地址||value.src;
            if (url) return {...value,url:String(url),parse:value.parse??value.jx??0};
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
    if(q.op==='player') {
        const input=String(q.id||q.value||'');
        const playSpec=rule.playerContent||rule.播放||rule.三级||rule.play||(rule.lazy===true?rule.lazy:null);
        const lazySpec=typeof rule.lazy==='function'||typeof rule.lazy==='string'&&String(rule.lazy).trim().startsWith('js:')?rule.lazy:null;
        let html='';
        if(playSpec || lazySpec) {
            let result;
            if(lazySpec) result=await evaluate(lazySpec,input,'','VOD');
            else if(js(playSpec)) result=await evaluate(playSpec,input,'','VOD');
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
            if(normalized.url||normalized.parse!=null) return normalized;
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
    if(spec==='*' && /\.(?:m3u8|mp4|flv|mpd|mkv)(?:[?#]|$)/i.test(url)) {
        return {list:[{vod_id:q.value,vod_name:url.split('/').pop().split('?')[0],vod_play_from:'直连',vod_play_url:'正片$'+url}]};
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
