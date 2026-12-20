/* Compact DOM for catalog selectors. All input lives inside the isolate and has no
 * effects: scripts, events, images, navigations and document writes are never run. */
(() => {
    const empty=new Set('area base br col embed hr img input link meta param source track wbr'.split(' '));
    const entities={amp:'&',lt:'<',gt:'>',quot:'"',apos:"'",nbsp:' '};
    const unescapeText=s=>String(s||'').replace(/&(#(?:x[\da-f]+|\d+)|[a-z]+);/gi,(m,k)=>{
        if (k[0]!=='#') return entities[k] || m;
        const code=Number(k.slice(1).replace(/^x/i,'0x'));
        return code>=0&&code<=0x10ffff?String.fromCodePoint(code):'';
    });
    // An internal symbol lets the UZ view expose mixed DOM child nodes
    // without replacing the element array with an accessor on every node.
    const elementChildren = Symbol();
    function tree(source,mode) {
        if (source && typeof source==='object' && source.children) return source;
        const html=String(source || '');
        const key=mode===elementChildren ? elementChildren : 'children';
        const root={tag:'',[key]:[],html,start:0,end:html.length,open:0,close:html.length,attrs:{}};
        const stack=[root];
        const tags=/<!--[\s\S]*?-->|<(\/?)([\w:-]+)\b((?:[^>"']|"[^"]*"|'[^']*')*)>/g;
        let n=0;
        for(const match of html.matchAll(tags)) {
            if (!match[2]) continue;
            const tag=match[2].toLowerCase();
            if(match[1]) {
                let i=stack.length-1;
                while(i>0 && stack[i].tag!==tag) i--;
                if(i>0) while(stack.length>i) {
                    const node=stack.pop();
                    node.close=match.index; node.end=node.tag===tag?match.index+match[0].length:match.index;
                }
                continue;
            }
            const attrs=Object.create(null);
            for(const a of match[3].matchAll(/([^\s=/>]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+)))?/g))
                attrs[a[1].toLowerCase()]=unescapeText(a[2]??a[3]??a[4]??'');
            const parent=stack[stack.length-1];
            const open=match.index+match[0].length;
            const node={tag,attrs,[key]:[],html,start:match.index,open,close:open,end:open,parent};
            parent[key].push(node);
            if(++n>18000 || stack.length>160) throw {kind:'rule'};
            if(!empty.has(tag) && !match[3].trim().endsWith('/')) stack.push(node);
        }
        while(stack.length>1) { const item=stack.pop();item.close=item.end=html.length; }
        return root;
    }
    const outer=n=>n?n.html.slice(n.start,n.end):'';
    const inner=n=>n?n.html.slice(n.open,n.close):'';
    // UZ may query attributes containing literal > signs. Its text view
    // must skip the whole quoted attribute. Preserve old selector callers.
    const text=(n,quoted)=>unescapeText(inner(n).replace(/<(script|style)\b[\s\S]*?<\/\1>/gi,'')
        .replace(quoted === true ? /<(?:[^<>"']|"[^"]*"|'[^']*')*>/g : /<[^>]*>/g,'')).replace(/\s+/g,' ').trim();
    function matches(n,sel) {
        const tag=sel.match(/^[\w_-]+/);
        if(tag && n.tag!==tag[0].toLowerCase()) return false;
        const attr=sel.replace(/\[([^\]]*)\]/g,'').replace(/:[\w-]+(?:\([^)]*\))?/g,'');
        for(const item of attr.matchAll(/([#.])([\w_-]+)/g)) {
            if(item[1]==='#'? n.attrs.id!==item[2] : !(n.attrs.class||'').split(/\s+/).includes(item[2])) return false;
        }
        for(const item of sel.matchAll(/\[([\w:-]+)(?:([*~^$|]?=)["']?([^"'[\]]*)["']?)?\]/g)) {
            const got=n.attrs[item[1]], val=item[3];
            if(got===undefined) return false;
            if(item[2] && !(item[2]==='*='?got.includes(val):item[2]==='^='?got.startsWith(val):
                item[2]==='$='?got.endsWith(val):item[2]==='~='?got.split(/\s+/).includes(val):got===val)) return false;
        }
        const nth=sel.match(/:nth-child\((\d+)\)/);
        if(nth && n.parent.children.indexOf(n)+1!==Number(nth[1])) return false;
        if(sel.includes(':first-child') && n.parent.children[0]!==n) return false;
        if(sel.includes(':last-child') && n.parent.children[n.parent.children.length-1]!==n) return false;
        const word=sel.match(/:contains\(([^)]*)\)/);
        return !word || text(n).includes(word[1].replace(/^["']|["']$/g,''));
    }
    function select(input,selector) {
        const root=tree(input);
        if(!selector || selector==='body' && root.tag) return [root];
        const found=new Set();
        if(selector.length>512) throw {kind:'rule'};
        for (const part of selector.split(',')) {
            let list=[root], direct=false;
            for (const step of part.trim().replace(/&&/g,' ').replace(/>/g,' > ').split(/\s+/)) {
                if(step==='>') {direct=true;continue;}
                if(!step) continue;
                let result=[];
                function visit(n) {
                    for(const child of n.children) {
                        if(matches(child,step)) result.push(child);
                        if(!direct) visit(child);
                    }
                }
                for(const item of list) visit(item);
                const slice=step.match(/:(eq|gt|lt)\((-?\d+)\)/);
                if (slice) {
                    let index=Number(slice[2]);if(index<0)index+=result.length;
                    result=slice[1]==='eq'?[result[index]].filter(Boolean):slice[1]==='gt'?result.slice(index+1):result.slice(0,index);
                } else if(/:first$/.test(step)) result=result.slice(0,1);
                else if(/:last$/.test(step)) result=result.slice(-1);
                list=Array.from(new Set(result));direct=false;
            }
            list.forEach(n=>found.add(n));
        }
        return Array.from(found).slice(0,1024);
    }
    function join(base,path) {
        if(!path||/^[a-z][\w+.-]*:/i.test(path))return path||'';
        const prefix=String(base||'').match(/^(https?:)\/\/[^/]+/i);
        if(!prefix) return path;
        if(path.startsWith('//'))return prefix[1]+path;
        let dir=base.split(/[?#]/)[0].slice(prefix[0].length)||'/';
        if (path.startsWith('?'))return prefix[0]+dir+path;
        if (path.startsWith('#'))return String(base).split('#')[0]+path;
        // Resolve only the path. Nested URLs, signed query values and form
        // payloads after the fragment separator must not lose any slashes.
        const end=path.search(/[?#]/);
        const suffix=end<0?'':path.slice(end);
        if (end>=0) path=path.slice(0,end);
        if(path.startsWith('/'))dir='/';else dir=dir.slice(0,dir.lastIndexOf('/')+1);
        const out=[];
        for(const part of (dir+path).split('/')) {
            if(part==='..')out.pop();
            else if(part && part!=='.')out.push(part);
        }
        return prefix[0]+'/'+out.join('/')+suffix;
    }
    function pdfh(fragment,rule) {
        if(!rule)return '';
        const parts=rule.split('&&'),key=parts.pop().toLowerCase();
        let root=tree(fragment);
        if(!parts.length && !root.tag && root.children.length===1) root=root.children[0];
        let node=select(root,parts.join(' '))[0];
        if(!node)return '';
        return key==='text'?text(node):key==='html'?inner(node):key==='outerhtml'?outer(node):node.attrs[key]||'';
    }
    const pdfa=(html,rule)=>select(html,rule).map(outer);
    const pd=(html,rule,base)=>join(base,pdfh(html,rule));
    function load(html) {
        const doc=tree(html);
        function wrap(list) {
            const arr=Array.from(list);
            arr.eq=i=>wrap([i<0?arr[arr.length+i]:arr[i]].filter(Boolean));
            arr.first=()=>arr.eq(0);arr.last=()=>arr.eq(-1);
            arr.each=callback=>{arr.forEach((n,i)=>callback.call(n,i,n));return arr;};
            arr.find=selector=>wrap(arr.flatMap(n=>select(n,selector)));
            arr.children=()=>wrap(arr.flatMap(n=>n.children));
            arr.attr=k=>arr[0]?.attrs[k];
            arr.html=()=>inner(arr[0]);arr.text=()=>arr.map(text).join('');
            arr.get=i=>i===undefined?arr:Array.prototype.at.call(arr,i);
            arr.toArray=()=>Array.from(arr);
            return arr;
        }
        return selector=>wrap(typeof selector==='string'?select(doc,selector):[selector].filter(Boolean));
    }
    globalThis.lgSelectors={pdfh,pdfa,pd,urljoin:join,joinUrl:join,load,htmlQuery:load,
        tree,inner,outer,text,select};
    // Not included in the legacy script's enumerable host bindings.
    Object.defineProperties(globalThis.lgSelectors,{
        decodeText:{value:unescapeText},elementChildren:{value:elementChildren}
    });
})();
''
