// Original static documents only. Exercise the UZ-specific, budgeted view
// and ensure it does not replace the selector used by older protocols.
import assert from 'node:assert/strict'
import '../app/src/main/assets/directory/Selectors.js'
import '../app/src/main/assets/directory/Modules.js'
const legacy = lgSelectors.select
await import('../app/src/main/assets/directory/UzSelectors.js')
await import('../app/src/main/assets/directory/UzVideo.js')
await import('../app/src/main/assets/directory/Directory.js')
assert.equal(lgSelectors.select,legacy)

const source = '<section><div><a href="/1" title="x y" class="item left" data-key="A, B > C">A</a>'+
    '<a id="current" href="/2" class="item">B</a><a href="/3" lang="zh-Hans">C</a>'+
    '<p><a href="/4">D</a></p></div></section>'
const simple = lgSelectors.tree(source)
const readText = node => lgSelectors.text(node,true)
const fresh = () => lgUzSelect({text:readText},(kind,code) => { throw new Error(kind+' '+code) })
const select = fresh()
const text = (query,root=simple,subset) => select(root,query,subset).map(readText).join('')
for (const [query,expected] of [
    ['a:not(#current)','ACD'], ['a[title="x y"]','A'], ['a + a','BC'], ['a ~ a','BC'],
    ['a:nth-of-type(2)','B'], ['a:nth-child(2)','B'], ['div:has(p)','ABCD'],
    ['a[data-key="A, B > C"]','A'], ['a[lang|="zh"]','C'], ['a[title="X Y" i]','A'],
    ['a[class~="left"]','A'], ['a[href^="/"][href$="2"]','B'], ['a[title][title*=" "]','A'],
    ['a:is(.left,#current)','AB'], ['a:not(.item, p)','CD'], ['a:contains("A")','A'],
    ['p:not(:has(> a.left))','D'], ['a:last-of-type','CD'], ['a:first-of-type','AD'],
    ['a:only-of-type','D'], ['a:only-child','D'], ['a:nth-of-type(2n + 1)','ACD'],
    ['a:nth-last-of-type(-n+2)','BCD'], ['a:nth-child(even)','B'], ['a:nth-last-child(3)','B'],
    ['a:first-child','AD'],['a:last-child','D'], ['a:eq(-1)','D'], ['a:gt(1)','CD'],
    ['a:lt(-1)','ABC'], ['a:even','AC'], ['a:odd','BD'], ['p a, div > a, a:last','ABCD']
]) {
    assert.equal(text(query),expected,query)
}
const div = select(simple,'div')[0], links = select(div,'> a')
assert.equal(text('> a',div),'ABC')
assert.equal(text(':scope > a',div),'ABC')
assert.equal(text(':first',simple,links),'A')
assert.equal(text(':last',simple,links),'C')
assert.equal(text('a:eq(1)',simple,links),'B')
assert.equal(text(':not(.item)',simple,links),'C')
assert.equal(text('a',simple,[]),'')
const interleaved = lgSelectors.tree('<main><b>X</b><i>0</i><b>Y</b><i>1</i><b>Z</b></main>')
assert.equal(text('b:nth-of-type(2)',interleaved),'Y')
assert.equal(text('b:nth-child(2)',interleaved),'')
assert.equal(text('b:nth-last-of-type(1)',interleaved),'Z')

for (const invalid of [
    'a:visible', 'a::before','a:not()', 'a:not(div a)', 'a:has(> )', 'a:nth-child(z)', 'div:has(> a:hovering-invalid)',
    'a:nth-child(1 2)','a:nth-child(9007199254740992)', 'a +', 'a > ~ a', 'a,', ',a',
    'a[title="x y"', 'a[title="x y" z]', 'a:nth-of-type(2))','a:hover',
    'a > :scope','a:is('.repeat(5)+'a'+')'.repeat(5), 'a'.repeat(513),
    Array(17).fill('a').join(','),Array(33).fill('a').join(' '),'.a'.repeat(65)
]) assert.throws(()=>text(invalid),/uzUnsupported SELECT/,invalid)

const many = lgSelectors.tree('<i></i>'.repeat(17999))
assert.equal(fresh()(many,'i').length,1024)
assert.equal(fresh()(many,'i:nth-of-type(17999)').length,1)
assert.throws(()=>fresh()(many,Array(16).fill('i').join(',')),/uzUnsupported SELECT/)
const repeated = fresh()
assert.throws(()=>{ for (let n=0;n<60;n++) repeated(many,'i') },/uzUnsupported SELECT/)
assert.throws(()=>lgSelectors.tree('<i></i>'.repeat(18001)),error=>error.kind==='rule')
assert.throws(()=>lgSelectors.tree('<i>'.repeat(161)),error=>error.kind==='rule')
// Materializing raw text is independently bounded. CSS traversal remains
// element-only and does not spend this lazy text budget.
for (const input of ['<!--item-->'.repeat(18001),'x'.repeat(4*1024*1024+1)]) {
    const view = lgUzNodes(lgSelectors,(kind,code)=>{throw new Error(kind+' '+code)})
    const node = view.tree('<p>'+input+'</p>').children[0]
    assert.equal(view.elements(node).length,0)
    assert.throws(()=>view.contents(node),/uzUnsupported SELECT/)
}
assert.equal(Object.keys(lgSelectors).includes('elementChildren'),false)
assert.equal(Object.keys(lgSelectors).includes('decodeText'),false)

async function invoke(body) {
    const main = 'async function getVideoDetail(){ const html='+JSON.stringify(source)+';'+body+'}'
    lgStart({main,op:'detail',value:'id',key:'test',uzVideo:101,_uzDiagnostic:true})
    await new Promise(resolve=>setImmediate(resolve))
    return JSON.parse(lgState())
}
const reply = await invoke('const $=cheerio.load(html);'+
    'const names=$("div").children("a").filter(":first").text()+parse(html).querySelector("a + a").text;'+
    'return {data:{vod_name:names}}')
assert.equal(reply.state,'done')
assert.equal(JSON.parse(reply.result).list[0].vod_name,'AB')
const attrs = await invoke(String.raw`
    const markup = '<a href="/work" onclick="throw Error()">title</a><img src="/photo">'
    const $ = cheerio.load(markup), doc = parse(markup)
    for (const node of [$('a')[0], doc.querySelector('a')]) {
        if (node.attributes.href !== '/work' || node.attribs.href !== '/work' || node.attrs.href !== '/work' ||
            node.getAttribute('HREF') !== '/work' || node.href !== '/work' || !node.hasAttribute('href') ||
            node.src !== undefined || node.getAttribute('missing') !== undefined || node.onclick !== undefined) throw Error()
    }
    if ($('img')[0].src !== '/photo' || doc.querySelector('img').src !== '/photo' ||
        $('article')[0] !== undefined || doc.querySelector('article') !== null) throw Error()
    return {data:{vod_name:'ok'}}
`)
assert.equal(attrs.state,'done')
const mixed = await invoke(String.raw`
    const markup = '<article>Raw &amp; <a> one </a><!--comment--> gap <a>two</a>!</article>'
    const $ = cheerio.load(markup), node = $('article')[0], links = $('a')
    if (node.children.length !== 6 || node.children[0].data !== 'Raw & ' ||
        node.children[2].type !== 'comment' || links[0].children[0].data !== ' one ' ||
        links.get(1).childNodes[0].data !== 'two' || links.contents().get(1).data !== 'two' ||
        links.get(0).nextSibling.data !== 'comment' || links.get(1).previousSibling.data !== ' gap ' ||
        $('article').children().length !== 2 || $('a:nth-child(2)').text() !== 'two' ||
        links.first().next().get(0) !== links.get(1) || $('a+a').length !== 1 ||
        links.last().siblings().length !== 1 || $('*').length !== 3) throw Error()
    const root = parse(markup).querySelector("article")
    if (root.children.length !== 2 || root.childNodes.length !== 6 ||
        root.childNodes[0].nodeType !== 3 || root.firstChild.data !== 'Raw & ' ||
        root.childNodes[1].firstChild.data !== ' one ' || root.lastChild.text !== '!') throw Error()
    return {data:{vod_name:links.get(1).children[0].data}}
`)
assert.equal(mixed.state,'done')
assert.equal(JSON.parse(mixed.result).list[0].vod_name,'two')
const large = await invoke(String.raw`
    const $ = cheerio.load('<ul>'+'<li><a href="/entry">item</a></li>'.repeat(8999)+'</ul>')
    const list = $('li a')
    if (list.length !== 1024 || list.first().get(0).attribs.href !== '/entry') throw Error()
    const children = $('ul')[0].children
    if (children.length !== 8999 || children.some(row => row.children[0].children[0].data !== 'item')) throw Error()
    return {data:{vod_name:'ok'}}
`)
assert.equal(large.state,'done')
for (const selector of ['parse(html).querySelector("a:visible")','cheerio.load(html)("a:visible")']) {
    const stopped = await invoke('const pending=req("https://example.org/ignored",{method:"POST"});'+
        'try{'+selector+'}catch{}await Promise.allSettled([pending]);return {data:{vod_name:"other"}}')
    assert.deepEqual(stopped,{state:'uzUnsupported',issue:'SELECT'})
}
console.log('UZ bounded static selector checks passed')
