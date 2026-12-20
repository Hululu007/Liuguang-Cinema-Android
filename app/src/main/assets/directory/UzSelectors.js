/* Static CSS queries for UZ only. Reuse the host's bounded element tree.
 * No browser, dynamic code, page events, native bridge or network access.
 * Reject unsupported syntax instead of silently dropping a qualifier. */
// Preserve the element-only tree for CSS. A provider reading raw child
// nodes additionally expects inline text and comments, including whitespace.
// Build that view only for the requested parent, without reparsing HTML.
globalThis.lgUzNodes = function(env,deny,trace) {
    const decode = globalThis.lgSelectors.decodeText;
    const raw = globalThis.lgSelectors.elementChildren, mixed = new WeakMap(), positions = new WeakMap();
    let nodes = 18000, units = 4 * 1024 * 1024;
    const elements = node => node?.[raw] ?? node?.children ?? [];
    function contents(node) {
        if (trace) trace.last = 'CHILD';
        if (mixed.has(node)) return mixed.get(node);
        if (!node || node.type === 'text' || node.type === 'comment') return [];
        const list = [];
        function append(type,start,end) {
            if (start >= end) return;
            if (--nodes < 0) deny('uzUnsupported','SELECT');
            const html = node.html;
            const data = type === 'comment' ? html.slice(start+4,end-3) : decode(html.slice(start,end));
            list.push({type,data,tag:'',attrs:Object.create(null),children:[],parent:node,
                html,start,end,open:start,close:end});
        }
        function gap(start,end) {
            if (start >= end) return;
            units -= end-start;
            if (units < 0) deny('uzUnsupported','SELECT');
            const part = node.html.slice(start,end);
            let cursor = 0;
            while (cursor < part.length) {
                const open = part.indexOf('<!--',cursor);
                const close = open < 0 ? -1 : part.indexOf('-->',open+4);
                if (close < 0) break;
                append('text',start+cursor,start+open);
                append('comment',start+open,start+close+3);
                cursor = close+3;
            }
            append('text',start+cursor,end);
        }
        let from = node.open;
        for (const child of elements(node)) {
            gap(from,child.start);
            list.push(child);
            from = child.end;
        }
        gap(from,node.close);
        list.forEach((child,i) => positions.set(child,i));
        mixed.set(node,Object.freeze(list));
        return list;
    }
    return {
        ...env, elements, contents, elementKey:raw,
        text:node => node?.type === 'text' ? node.data : node?.type === 'comment' ? '' : env.text(node,true),
        adjacent(node,step) {
            if (!node?.parent) return null;
            const nodes = contents(node.parent);
            return nodes[positions.get(node)+step] ?? null;
        }
    };
};

globalThis.lgUzSelect = function(env,deny) {
    const reject = () => deny('uzUnsupported','SELECT');
    const children = env.elements ?? (node=>node.children);
    const cache = new Map(), offsets = new WeakMap();
    let remaining = 2000000, queryBudget;
    function spend(amount = 1) {
        if (!Number.isSafeInteger(amount) || amount < 0) reject();
        remaining -= amount;
        queryBudget -= amount;
        if (remaining < 0 || queryBudget < 0) reject();
    }
    // Compute sibling positions once per parent, including interleaved tags.
    function offset(node) {
        if (!offsets.has(node)) {
            const peers = node.parent && children(node.parent);
            if (!Array.isArray(peers)) reject();
            const types = new Map();
            for (let i = 0; i < peers.length; ++i) {
                spend();
                const child = peers[i];
                if (!types.has(child.tag)) types.set(child.tag,{count:0});
                const type = types.get(child.tag);
                offsets.set(child,{index:i,rank:++type.count,type});
            }
        }
        return offsets.get(node) || reject();
    }
    function nth(name,expression) {
        const same = name.endsWith('of-type'), last = name.includes('last');
        const value = expression === 'odd' ? '2n+1' : expression === 'even' ? '2n' : expression;
        const linear = /^([+-]?\d*)n([+-]\d+)?$/.exec(value);
        if (!linear && !/^[+-]?\d+$/.test(value)) reject();
        const a = !linear ? 0 : linear[1] === '-' ? -1 : Number(linear[1].replace(/^\+$/,'1') || '1');
        const b = linear ? Number(linear[2] || 0) : Number(value);
        if (!Number.isSafeInteger(a) || !Number.isSafeInteger(b)) reject();
        return node => {
            if (!node.parent) return false;
            const at = offset(node);
            const count = same ? at.type.count : children(node.parent).length;
            const rank = same ? at.rank : at.index + 1;
            if (name.startsWith('only-')) return count === 1;
            const delta = (last ? count + 1 - rank : rank) - b;
            return a === 0 ? delta === 0 : delta % a === 0 && delta / a >= 0;
        };
    }
    function attribute(name,op,wanted,ignoreCase) {
        name = name.toLowerCase();
        if (ignoreCase) wanted = wanted.toLowerCase();
        return node => {
            let got = node.attrs?.[name];
            if (typeof got !== 'string') return op === '!=';
            if (!op) return true;
            spend(Math.ceil(got.length / 16));
            if (ignoreCase) got = got.toLowerCase();
            switch (op) {
                case '=': return got === wanted;
                case '!=': return got !== wanted;
                case '~=': return !!wanted && got.split(/\s+/).includes(wanted);
                case '|=': return got === wanted || got.startsWith(wanted+'-');
                case '*=': return !!wanted && got.includes(wanted);
                case '^=': return !!wanted && got.startsWith(wanted);
                case '$=': return !!wanted && got.endsWith(wanted);
                default: reject();
            }
        };
    }
    function compile(selector) {
        let rest = selector, parts = 0;
        const read = pattern => {
            const token = pattern.exec(rest);
            if (token) rest = rest.slice(token[0].length);
            return token;
        };
        const required = pattern => read(pattern) || reject();
        const skip = () => read(/^\s+/);
        function literal(attr) {
            const quoted = read(/^"((?:[^"\\]|\\.)*)"|^'((?:[^'\\]|\\.)*)'/);
            if (quoted) return (quoted[1] ?? quoted[2]).replace(/\\(["'\\])/g,'$1');
            return required(attr ? /^[\w\u0080-\uffff.:\/%-]+/ : /^[^"'()]+/)[0].trim();
        }
        function pseudo(step,depth) {
            const name = required(/^:([\w-]+)/)[1].toLowerCase();
            const add = fn => step.tests.push(fn);
            if (name === 'scope') { step.scope = true; return; }
            if (/^(?:first|last|only)-(?:child|of-type)$/.test(name)) return add(nth(name,'1'));
            if (/^(?:first|last|odd|even)$/.test(name)) {
                if (step.position) reject();
                step.position = {name};
                return;
            }
            required(/^\(\s*/);
            if (/^nth-(?:last-)?(?:child|of-type)$/.test(name)) {
                const expr = required(/^(?:odd|even|[+-]?\d*n(?:\s*[+-]\s*\d+)?|[+-]?\d+)/i)[0].toLowerCase().replace(/\s+/g,'');
                add(nth(name,expr));
            } else if (/^(?:eq|gt|lt)$/.test(name)) {
                const index = Number(required(/^[+-]?\d+/)[0]);
                if (step.position || !Number.isSafeInteger(index)) reject();
                step.position = {name,index};
            } else if (name === 'contains') {
                const needle = literal(false);
                if (!needle) reject();
                add(node => {
                    spend(Math.ceil((node.close - node.open) / 16));
                    return env.text(node).includes(needle);
                });
            } else if (name === 'is' || name === 'not' || name === 'has') {
                const inner = parse(depth+1);
                if (name === 'has') {
                    add(node => inner.some(path => run(node,path).length > 0));
                } else {
                    if (inner.some(path => path.length !== 1 || path[0].op || path[0].position || path[0].scope)) reject();
                    add(node => inner.some(path => matches(node,path[0])) === (name === 'is'));
                }
            } else reject();
            required(/^\s*\)/);
        }
        function parse(depth) {
            if (depth > 4) reject();
            const groups = [];
            let path = [];
            for (;;) {
                skip();
                const op = read(/^[>+~]/)?.[0] || '';
                skip();
                const step = {op,tests:[]}, before = rest.length;
                const tag = read(/^(?:\*|[\w\u0080-\uffff-]+)/)?.[0].toLowerCase();
                if (tag && tag !== '*') step.tests.push(node => node.tag === tag);
                while (/^[.#[:]/.test(rest)) {
                    if (++parts > 64 || step.position) reject();
                    const id = read(/^([.#])([\w\u0080-\uffff-]+)/);
                    if (id) {
                        step.tests.push(id[1] === '#' ? attribute('id','=',id[2]) : attribute('class','~=',id[2]));
                    } else if (read(/^\[\s*/)) {
                        const key = required(/^[\w\u0080-\uffff:-]+/)[0];
                        skip();
                        const op = read(/^[*~^$|!]?=/)?.[0];
                        skip();
                        const value = op && literal(true);
                        const ignore = op && read(/^\s+([is])/i)?.[1].toLowerCase() === 'i';
                        required(/^\s*\]/);
                        step.tests.push(attribute(key,op,value,ignore));
                    } else pseudo(step,depth);
                }
                if (before === rest.length || ++parts > 64 || path.length >= 32 ||
                    step.scope && (op || path.length)) reject();
                path.push(step);
                const spaced = skip();
                if (!rest || rest[0] === ')') {
                    if (!!rest !== !!depth) reject();
                    return [...groups,path];
                }
                if (read(/^,/)) {
                    if (groups.length >= 15) reject();
                    groups.push(path);
                    path = [];
                } else if (!spaced && !/^[>+~]/.test(rest)) reject();
            }
        }
        return parse(0);
    }
    function matches(node,step) {
        spend(1 + step.tests.length);
        return step.tests.every(test => test(node));
    }
    function position(list,filter) {
        if (!filter) return list;
        const {name,index} = filter, i = index < 0 ? list.length + index : index;
        switch (name) {
            case 'first': return list.slice(0,1);
            case 'last': return list.slice(-1);
            case 'even': case 'odd': return list.filter((_,k) => k % 2 === (name === 'odd' ? 1 : 0));
            case 'eq': return list[i] ? [list[i]] : [];
            case 'lt': return list.slice(0,Math.max(i,0));
            case 'gt': return list.slice(Math.max(i+1,0));
        }
    }
    function run(root,path,subset) {
        let list = [root];
        for (const step of path) {
            const seen = new Set(), result = [];
            function visit(node,depth = 0) {
                spend();
                if (depth > 160) reject();
                if (seen.has(node)) return;
                seen.add(node);
                if (matches(node,step)) result.push(node);
                if (depth) for (const child of children(node)) visit(child,depth+1);
            }
            if (step.scope) visit(root);
            else if (subset && path.length === 1 && !step.op) {
                for (const item of subset) visit(item);
            } else for (const node of list) {
                if (step.op === '+' || step.op === '~') {
                    if (!node.parent) continue;
                    const peers = children(node.parent);
                    for (let i = offset(node).index+1; i < peers.length; ++i) {
                        if (seen.has(peers[i])) break;
                        visit(peers[i]);
                        if (step.op === '+') break;
                    }
                } else for (const child of children(node)) visit(child,step.op === '>' ? 0 : 1);
            }
            list = position(result,step.position);
            if (!list.length) break;
        }
        return list;
    }
    return (root,selector,subset) => {
        if (typeof selector !== 'string' || selector.length > 512) reject();
        if (!selector.trim()) return [];
        queryBudget = 300000;
        spend(selector.length);
        let groups = cache.get(selector);
        if (!groups) {
            groups = compile(selector);
            if (cache.size < 64) cache.set(selector,groups);
        }
        const found = new Set();
        for (const path of groups) for (const item of run(root,path,subset)) found.add(item);
        const result = Array.from(found);
        if (!subset && groups.length > 1) result.sort((a,b) => a.start-b.start);
        return result.slice(0,1024);
    };
};
''
