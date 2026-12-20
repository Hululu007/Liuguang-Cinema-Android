// Original, offline fixtures. No provider script, address, cookie or network.
import assert from 'node:assert/strict'
import '../app/src/main/assets/directory/Selectors.js'
import '../app/src/main/assets/directory/Modules.js'
import '../app/src/main/assets/directory/UzSelectors.js'
import '../app/src/main/assets/directory/UzVideo.js'
import '../app/src/main/assets/directory/Directory.js'

async function state() {
    await new Promise(resolve => setImmediate(resolve))
    return JSON.parse(lgState())
}
async function run(main,op='home',value='',filters={}) {
    lgStart({main,op,value,page:1,key:'test',uzHome:'https://example.org/base/index',uzVideo:101,filters})
    return state()
}
const done = reply => {
    assert.equal(reply.state,'done')
    return JSON.parse(reply.result)
}
const fixture = String.raw`
const appConfig = {webSite:'',uzTag:''}
async function getClassList() {
    const $ = cheerio.load('<main><div class="nav"><a data-id="0">首页</a><i>分隔</i><a data-id="1">新片</a></div></main>')
    const nodes = $('main .nav').children('a')
    if (!nodes.first().parent().hasClass('nav') || nodes.last().prev().text() !== '分隔' ||
        nodes.first().next().next().text() !== '新片' || nodes.first().siblings('a').length !== 1 ||
        nodes.first().parents('main').length !== 1) throw Error()
    const items = nodes.map(function(index,element) {
        if (this !== element || index !== Number($(element).attr('data-id'))) throw Error()
        return {type_id:index,type_name:$(element).text(),hasSubclass:true}
    }).get()
    return {data:[null,{},...items,items[0]]}
}
async function getVideoList(args) {
    const result = await req('../api/list',{queryParameters:{id:args.url}})
    const $ = cheerio.load(result.data)
    const items = $('li').filter('.item').map((i,n)=>({
        vod_id:$('a',n).attr('href'), vod_name:$(n).find('a').text()
    })).get()
    return {data:items}
}
`
const home = done(await run(fixture))
assert.deepEqual(home.class,[{type_id:'uz.c:0',type_name:'首页'},{type_id:'uz.c:1',type_name:'新片'}])
const request = await run(fixture,'category','uz.c:1')
assert.equal(request.state,'get')
assert.equal(request.url,'https://example.org/api/list?id=1')
lgSupply({code:200,content:'<ul><li>其它</li><li class="item"><a href="/work">片名</a></li></ul>'})
const list = done(await state()).list
assert.equal(list.length,1)
assert.equal(list[0].vod_name,'片名')
assert.equal(list[0].vod_id,'/work')
const nodes = String.raw`
function getVideoDetail() {
    const $ = cheerio.load('<main><h1>片名</h1><span>其它</span><a data-file-id="12" data-keep="001" href="/raw" name="not-a-tag" onclick="throw Error()">链接</a></main>')
    const row = $('a').get(0)
    if (row.name!=='a' || row.type!=='tag' || row.parent.name!=='main' || row.prev.name!=='span' ||
        row.attribs.href !== '/raw' || row.onclick !== undefined || $('a').prop('href') !== '/raw' ||
        $('a').data('fileId') !== 12 || $('a').data().keep !== '001' || $('a').closest('main').length!==1 ||
        $('h1').nextAll().length !== 2 || $('a').prop('nodeName') !== 'A') throw Error()
    return {data:{vod_name:$('a').prevAll('h1').text(),vod_id:row.attribs.href}}
}
`
assert.equal(done(await run(nodes,'detail','/raw')).list[0].vod_name,'片名')
const sub = String.raw`
function getClassList(){return [{type_id:1,type_name:'多级',hasSubclass:1}]}
function getSubclassList(){
    return {data:{class:[{type_id:'a',type_name:'甲'},{type_id:'b',type_name:'乙'}],
        filter:[{name:'年份',list:[{key:'year',id:'',name:'全部'},null,
          {key:'year',id:'2026',name:'新片',custom:4},{key:'year',id:'2026',name:'新片'}]}]}}
}
function getSubclassVideoList(args){
    const filter = args.filter[0]
    return {data:[null,{vod_id:args.subclassId,vod_name:filter.name+(filter.custom||'')}]}
}
`
const id = done(await run(sub)).class[0].type_id
assert.equal(id,'uz.s:1')
const groups = done(await run(sub,'category',id)).filters[id]
assert.equal(groups[1].value.length,2)
const selected = {uzSub:groups[0].value[1].v,uzF0:groups[1].value[1].v}
const chosen = done(await run(sub,'category',id,selected)).list[0]
assert.equal(chosen.vod_id,'b')
assert.equal(chosen.vod_name,'新片4')
assert.equal((await run(sub,'category',id,{uzF0:'unknown'})).state,'uzFilter')
assert.equal((await run('const getClassList=()=>({data:[null,{}]})')).state,'uzFormat')
assert.equal((await run('const getClassList=()=>({data:[{}],error:"blocked"})')).state,'uzRejected')
assert.equal((await run('async function getClassList(){try{await getEnv("x","y")}catch{}return {data:[]}}')).state,'uzEnvironment')
assert.equal((await run('async function getClassList(){return req("/a",{method:"PATCH"})}')).state,'uzUnsupported')
assert.deepEqual(await run('async function getClassList(){try{await getEnv("x","y")}catch{} return req("/blocked")}'),
    {state:'uzEnvironment'})
assert.deepEqual(await run('async function getClassList(){await Promise.allSettled([req("/blocked"),req("/write",{method:"DELETE"})]);return {data:[]}}'),
    {state:'uzUnsupported'})
const detail = String.raw`
function getVideoDetail(args) {
    const $ = cheerio.load('<article><h1>电影</h1><div><a href="https://pan.quark.cn/s/sample">网盘</a></div></article>')
    const row = new VideoDetail({vod_id:args.url,vod_name:$('h1').text()})
    row.panUrls = $('h1').next().children('a').map((i,n)=>$(n).attr('href')).get()
    return formatBackData({data:row})
}
`
const shared = done(await run(detail,'detail','abc')).list[0]
assert.deepEqual(shared.uzPanUrls,['https://pan.quark.cn/s/sample'])
assert.equal(shared.vod_play_url,'')
assert.equal(shared.vod_name,'电影')
const mixed = done(await run('function searchVideo(){return {data:[{goSearch:true,vod_name:"片名",vod_id:"raw",vod_play_url:"internal"},{vod_id:2,vod_name:"可播放",panUrls:["internal"]}]}}','search','x'))
assert.equal(mixed.list.length,2)
assert.equal(mixed.list[0].uzGoSearch,true)
assert.equal(mixed.list[0].vod_id,undefined)
assert.equal(mixed.list[0].vod_play_url,undefined)
assert.equal(mixed.list[1].uzPanUrls,undefined)
const arrayDetail = done(await run('const getVideoDetail=()=>({data:{vod_name:"电影",vod_play_from:["线路"],vod_play_url:[{name:"片段",url:"/raw"}]}})','detail','abc')).list[0]
assert.deepEqual(arrayDetail.vod_play_from,['线路'])
assert.deepEqual(arrayDetail.vod_play_url,[{name:'片段',url:'/raw'}])
assert.equal((await run('const getVideoDetail=()=>({data:{goSearch:true,vod_id:"wrong"}})','detail','abc')).state,'uzFormat')
assert.equal((await run('function getClassList(){const $=cheerio.load("<p>hello</p>");try{$("p").html("write")}catch{}return {data:[]}}')).state,'uzUnsupported')
const advisory = String.raw`
async function getClassList() {
    await toast('公开片单的使用说明 · dynamic-id')
    await toast({msg:'仅供个人学习',duration:2000})
    return {data:[{type_id:1,type_name:'目录'}]}
}
`
const advice = await run(advisory)
assert.equal(done(advice).uzNotice,true)
assert.equal(done(advice).class.length,1)
assert.equal(JSON.stringify(advice).includes('dynamic-id'),false)
assert.equal(JSON.stringify(advice).includes('仅供个人学习'),false)
for(const [value,expected] of [
    ['请先登录','uzEnvironment'], ['请输入验证码','uzEnvironment'], ['Access denied','uzEnvironment'],
    ['无权查看当前资源','uzEnvironment'],['HTTP 403','uzEnvironment'],['DENIED','uzEnvironment'],
    ['请点击以查看详细说明','uzUnsupported'],['请打开外部应用','uzUnsupported'],
    ['加载失败','uzRejected'],['服务已停用','uzRejected'],['无法访问当前资源','uzRejected'],
    [{message:'详情',action:'open'},'uzUnsupported']
]) {
    const body='async function getClassList(){try{await toast('+JSON.stringify(value)+')}catch{}return {data:[{type_id:1,type_name:"目录"}]}}'
    assert.deepEqual(await run(body),{state:expected})
}
assert.deepEqual(await run('function getClassList(){toast("说明");return {data:[]}}'),{state:'uzRejected'})
assert.deepEqual(await run('function getClassList(){toast("说明");return {data:[],error:"failure"}}'),{state:'uzRejected'})
assert.deepEqual(await run('async function getClassList(){try{toast("已停用")}catch{}return req("/ignored")}'),{state:'uzRejected'})
for (const [note,expected] of [
    ['已停用','uzRejected'],['访问错误','uzRejected'],['请登录','uzEnvironment'],['请确认','uzUnsupported']
]) {
    const main = 'async function getClassList(){const pending=req("/ignored",{method:"POST"});'+
        'try{toast('+JSON.stringify(note)+')}catch{}await Promise.allSettled([pending]);'+
        'return {data:[{type_id:1,type_name:"目录"}]}}'
    assert.deepEqual(await run(main),{state:expected})
    const top = 'req("/ignored",{method:"POST"}).catch(()=>{});'+
        'try{toast('+JSON.stringify(note)+')}catch{};throw Error("other")'
    assert.deepEqual(await run(top),{state:expected})
}
const replay = String.raw`
async function getClassList(){
    try {
        const response = await req('/class')
        if(response.code !== 200) return {error:'upstream'}
        return {data:[{type_id:1,type_name:'片单'}]}
    } catch(e) {
        toast('读取失败：'+e.message)
        return {error:'blocked'}
    }
}
`
assert.equal((await run(replay)).state,'get')
lgSupply({code:200,content:'ok'})
assert.equal(done(await state()).uzNotice,undefined)
for(const [reason,expected] of [
    ['服务已停用','uzRejected'],['站点错误','uzRejected'],['请确认','uzUnsupported'],['访问受限','uzEnvironment']
]) {
    const blocked = replay.replace("'读取失败：'",JSON.stringify(reason+'：'))
    assert.deepEqual(await run(blocked),{state:expected})
}
// The same URL may appear in the fallback and in multiple renditions.
// Extra requirements must survive order, fragments, and relative references.
const player = data => run('const getVideoPlayUrl=()=>('+JSON.stringify(data)+')','player','part')
const restricted = 'https://example.org/source'
const direct = 'https://example.org/video'
for(const hint of [{isSniffer:true},{audioUrl:'https://example.org/audio'}]) {
    const row = {url:restricted,...hint}
    for(const urls of [[row,restricted],[restricted,row],[row,'/source#quality'],[row,'https://EXAMPLE.org/source']]) {
        assert.deepEqual(await player({urls,data:restricted}),{state:'uzPageBlocked'})
        const mixed=done(await player({urls:[...urls,{url:direct,name:'高清'}],data:restricted}))
        assert.deepEqual(mixed.url.map(row=>row.url),[direct])
    }
    const distinct = restricted+'?rendition=independent'
    assert.deepEqual(done(await player({urls:[row,distinct]})).url.map(item=>item.url),[distinct])
}
assert.deepEqual(await player({sniffer:{url:restricted},urls:[restricted]}),{state:'uzPageBlocked'})
assert.deepEqual(done(await player({sniffer:{url:restricted},urls:[restricted,direct]})).url.map(row=>row.url),[direct])
console.log('UZ offline compatibility checks passed')
