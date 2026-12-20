// Offline, original protocol fixtures only. No subscription, external module or network.
import assert from 'node:assert/strict'
import '../app/src/main/assets/directory/Selectors.js'
import '../app/src/main/assets/directory/Modules.js'
import '../app/src/main/assets/directory/Rules.js'
import '../app/src/main/assets/directory/UzSelectors.js'
import '../app/src/main/assets/directory/UzVideo.js'
import '../app/src/main/assets/directory/Directory.js'

async function state() {
    await new Promise(resolve => setImmediate(resolve))
    return JSON.parse(lgState())
}
async function run(main, op='home', value='', other={}) {
    lgStart({main,op,value,page:1,key:'test',uzHome:'https://example.org',uzVideo:101,filters:{},...other})
    return state()
}
async function result(...args) {
    const reply = await run(...args)
    assert.equal(reply.state, 'done')
    return JSON.parse(reply.result)
}
const fixture = String.raw`
const appConfig = {webSite:'',uzTag:''}
async function getClassList(args) {
    if (appConfig.webSite !== args.url || appConfig.uzTag !== 'test') throw Error()
    const rep = new RepVideoClassList()
    rep.data.push(new VideoClass({type_id:1,type_name:'单级'}))
    rep.data.push({type_id:'series',type_name:'多级',hasSubclass:true})
    return formatBackData(rep)
}
const getVideoList = args => ({total:4,data:[{vod_id:args.url,vod_name:'单级'+args.page}]})
function getSubclassList(args) {
    if (args.url !== 'series') throw Error()
    const rep = new RepVideoSubclassList()
    rep.data.class.push({type_id:'a',type_name:'甲'},{type_id:'b',type_name:'乙'})
    rep.data.filter.push({name:'年份',list:[{key:'year',name:'全部',id:''},{key:'year',name:'去年',id:'last',hint:4}]})
    return JSON.stringify(rep)
}
async function getSubclassVideoList(args) {
    if (args.mainClassId !== 'series') throw Error()
    const selected = args.filter[0]
    if (selected.key !== 'year' || selected.id === 'last' && selected.hint !== 4) throw Error()
    const rep = new RepVideoList()
    rep.data.push(new VideoDetail({vod_id:args.subclassId,vod_name:selected.name,topRightRemarks:String(args.page)}))
    return rep
}
const searchVideo = args => ({data:[{vod_id:args.page,vod_name:args.searchWord}]})
function getVideoDetail(args) {
    return {data:{vod_name:'测试',vod_play_from:'甲',vod_play_url:'第一集$one#第二集$two'}}
}
function getVideoPlayUrl(args) {
    if (args.flag !== '甲' || args.url !== 'two') throw Error()
    const rep = new RepVideoPlayUrl()
    rep.headers = {Referer:'https://example.org/'}
    rep.urls.push({name:'普通',url:'https://example.org/a.mp4',priority:1},
       {name:'清晰',url:'https://example.org/b.mp4',priority:8,headers:{'User-Agent':'demo'}})
    rep.data = 'https://example.org/b.mp4'
    return rep
}
`
const home = await result(fixture)
assert.deepEqual(home.class.map(c=>c.type_id),['uz.c:1','uz.s:series'])
assert.deepEqual(home.list,[])
const first = await result(fixture,'category','uz.c:1')
assert.equal(first.list[0].vod_name,'单级1')
assert.equal(first.limit,1)
const category = 'uz.s:series'
const sub = await result(fixture,'category',category)
assert.deepEqual(sub.list.map(f=>f.vod_name),['全部'])
const [types,years] = sub.filters[category]
assert.equal(types.value[0].v,'')
assert.equal(years.value[0].v,'')
const filters = {[types.key]:types.value[1].v,[years.key]:years.value[1].v}
const other = await result(fixture,'category',category,{filters,page:3})
assert.equal(other.list[0].vod_id,'b')
assert.equal(other.list[0].vod_name,'去年')
assert.equal(other.list[0].vod_remarks,'3')
for(const fields of [{uzF0:'wrong'},{stale:'bad'}])
    assert.equal((await run(fixture,'category',category,{filters:fields})).state,'uzFilter')
assert.equal((await result(fixture,'search','专辑& +',{page:2})).list[0].vod_name,'专辑& +')
const detail = await result(fixture,'detail','item')
assert.equal(detail.list[0].vod_id,'item')
assert.equal(detail.list[0].vod_play_url,'第一集$one#第二集$two')
const played = await result(fixture,'player','two',{flag:'甲'})
assert.equal(played.parse,0)
assert.deepEqual(played.url.map(a=>a.name),['清晰','普通'])
assert.deepEqual(played.url[0].headers,{'User-Agent':'demo',Referer:'https://example.org/'})
const relative = await result('const searchVideo=()=>({data:[{vod_id:"/id",vod_name:"相对地址",vod_pic:"/poster.jpg"}]})','search','词')
assert.equal(relative.list[0].vod_id,'/id')
assert.equal(relative.list[0].vod_pic,'https://example.org/poster.jpg')
const rawEpisode = await result('const getVideoPlayUrl=args=>({data:args.url==="/opaque"?"./clip.m3u8":""})','player','/opaque')
assert.equal(rawEpisode.url[0].url,'https://example.org/clip.m3u8')
assert.deepEqual(await run('const getVideoPlayUrl=()=>({data:"opaque"})','player','id'),{state:'uzPlayer'})
const legacy = 'class Provider extends WebApiBase {async getClassList(){return {data:[{type_id:this.uzTag,type_name:this.webSite}]}}}\nconst legacySite=new Provider()'
assert.equal((await result(legacy,'home','',{uzVideo:100,uzBinding:'legacySite'})).class[0].type_name,'https://example.org')
assert.equal((await run(legacy,'home','',{uzVideo:100,uzBinding:'legacySite.x'})).state,'uzUnsupported')

const network = String.raw`
async function searchVideo(args) {
    const value = Number(await UZUtils.getStorage('count') || 0) + 1
    await UZUtils.setStorage({key:'count',value})
    const first = await req('https://example.org/text',{queryParameters:{q:args.searchWord},responseType:ReqResponseType.plain})
    const doc = parse(first.data)
    const title = doc.querySelector('a').text
    const path = cheerio.load(first.data)('a').attr('href')
    const next = await req('https://example.org'+path,{method:'POST',headers:{'Content-Type':'application/json'},data:{title}})
    const last = await req('https://example.org/ready')
    return {data:[{vod_name:next.data.title,vod_id:last.data}]}
}
`
let phase = await run(network,'search','a+b')
assert.equal(phase.state,'get')
assert.equal(phase.url,'https://example.org/text?q=a%2Bb')
lgSupply({code:200,content:'<a href="/submit">测试</a>'})
phase = await state()
assert.equal(phase.state,'get')
assert.equal(phase.url,'https://example.org/submit')
assert.equal(phase.method,'POST')
assert.equal(phase.body,'{"title":"测试"}')
lgSupply({code:200,content:'{"title":"结果"}',headers:{'content-type':'application/json'}})
phase = await state()
assert.equal(phase.method,'GET')
assert.equal(phase.url,'https://example.org/ready')
lgSupply({code:200,content:'done'})
phase = await state()
assert.equal(phase.state,'done')
assert.equal(JSON.parse(phase.result).list[0].vod_name,'结果')
assert.deepEqual(Object.values(phase.local),['1'])

for (const [code,expected] of [
    ['getEnv("test","field")','uzEnvironment'],
    ['setEnv("test","field","value")','uzEnvironment'],
    ['goToVerify("https://example.org")','uzEnvironment'],
    ['openWebToBindEnv({})','uzEnvironment'],
    ['req("https://example.org",{responseType:"stream"})','uzUnsupported'],
    ['req("https://example.org",{method:"DELETE"})','uzUnsupported']
]) {
    const reply = await run('async function getClassList(){try { await '+code+' } catch(_){} return {data:[]}}')
    assert.deepEqual(reply,{state:expected})
}
assert.deepEqual(await run('const getClassList=()=>({error:"private detail",data:[]})'),{state:'uzRejected'})
assert.deepEqual(await run('const getClassList=()=>({data:{}})'),{state:'uzFormat'})
assert.deepEqual(await run('const getClassList=()=>({data:[]})','search'),{state:'missing'})
for(const data of [
    {data:'https://example.org/page',sniffer:{url:'https://example.org/page'}},
    {urls:[{url:'https://example.org/part',audioUrl:'https://example.org/sound'}]},
    {urls:[{url:'https://example.org/part',isSniffer:true}],data:'https://example.org/part'}
]) {
    const reply = await run('const getVideoPlayUrl=()=>('+JSON.stringify(data)+')','player','part')
    assert.deepEqual(reply,{state:'uzPageBlocked'})
}
assert.deepEqual(await run('const getVideoPlayUrl=()=>({data:"file:///local"})','player','part'),{state:'uzPlayer'})
const staticResult = data => run('const getVideoPlayUrl=()=>('+JSON.stringify(data)+')','player','part',{_uzPage:true})
const page = 'https://example.org/watch'
const ua = 'Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/130.0 Mobile Safari/537.36'
for (const response of [
    {sniffer:{url:page,ua}},
    {urls:[{url:'/watch',isSniffer:true,snifferUA:ua}]},
    {sniffer:{url:page,ua},urls:[{url:'/watch',isSniffer:true,snifferUA:ua}]}
]) assert.deepEqual(JSON.parse((await staticResult(response)).result),{uzStaticPage:{url:page,ua}})
for (const response of [
    {sniffer:{url:page,ua:' '}},
    {sniffer:{url:page,ua:false}},
    {sniffer:{url:page,ua:ua+'\r\nCookie: private'}},
    {sniffer:{url:page,ua:ua+' '.repeat(256)}},
    {sniffer:{url:page,ua},urls:[{url:page,isSniffer:true,snifferUA:ua.replace('130','131')}]},
    {urls:[{url:page,isSniffer:true,snifferUA:{}}]}
]) assert.deepEqual(await staticResult(response),{state:'uzBrowser'})
for (const response of [
    {sniffer:{url:'/watch'}},
    {data:page,sniffer:{url:page},danMu:[],headers:{},urls:[]},
    {sniffer:{url:'/watch',ua:'',timeOut:30,retry:1}},
    {sniffer:{url:'/watch',ua:null,timeOut:null,retry:0}},
    {urls:[{url:page,isSniffer:true,headers:{},priority:3}]},
    {urls:[{url:page,name:'清晰',isSniffer:true,priority:1,snifferUA:'',timeOut:12,retry:1,
        headers:{},audioUrl:'',subtitleUrl:null,platformUrl:''}]},
    {sniffer:{url:page,ua:'',timeOut:30,retry:0},
        urls:[{url:'/watch',isSniffer:true,snifferUA:null,timeOut:12,retry:0}]},
    {urls:[{url:'/watch',isSniffer:1,name:'线路'}],data:page}
]) {
    const checked=await staticResult(response)
    assert.equal(checked.state,'done')
    assert.deepEqual(JSON.parse(checked.result),{uzStaticPage:page})
}
for(const response of [
    {sniffer:{url:page,script:'unsupported'}},
    {sniffer:{url:page,regex:'unsupported'}},
    {sniffer:{url:page,ua,script:'unsupported'}},
    {sniffer:{url:page,domain:''}},
    {sniffer:{url:page,token:null}},
    {sniffer:{url:page,script:'',timeOut:30,retry:1}},
    {sniffer:{url:page,retry:true}},
    {sniffer:{url:page,timeOut:12}},
    {sniffer:{url:page,timeOut:'30'}},
    {sniffer:'unsupported',urls:[{url:page,isSniffer:true}]},
    {sniffer:[{url:page}],urls:[{url:page,isSniffer:true}]},
    {sniffer:{url:page},headers:{Cookie:'test'}},
    {sniffer:{url:page},data:'https://example.org/different'},
    {sniffer:{url:'file:///watch'}},
    {urls:[{url:page,isSniffer:true,audioUrl:'/track'}]},
    {urls:[{url:page,isSniffer:true,subtitleUrl:'/subtitle'}]},
    {urls:[{url:page,isSniffer:true,platformUrl:'/platform'}]},
    {urls:[{url:page,isSniffer:true,timeOut:30}]},
    {urls:[{url:page,isSniffer:true,retry:2}]},
    {urls:[{url:page,isSniffer:true,script:'unsupported'}]},
    {urls:[{url:page,isSniffer:true,headers:{Authorization:'test'}}]},
    {urls:[{url:page,isSniffer:true},{url:'/other',isSniffer:true}]}
]) assert.deepEqual(await staticResult(response),{state:'uzPageBlocked'})
for (const [response, issue, permitted = true] of [
    [{sniffer:{url:page}},'SNIFFORIGIN',false],
    [{sniffer:{url:page,script:'private'}},'SNIFFSCRIPT'],
    [{sniffer:{url:page,timeout:4}},'SNIFFOPTIONS'],
    [{sniffer:{url:page,timeOut:4,retry:1}},'SNIFFOPTIONS'],
    [{sniffer:{url:page,ua:'private',timeOut:30,retry:1}},'SNIFFUA'],
    [{urls:[{url:page,isSniffer:true,snifferUA:'private',timeOut:12,retry:1}]},'SNIFFUA'],
    [{sniffer:{url:page},headers:{Cookie:'private'}},'SNIFFHEADER'],
    [{sniffer:{url:'file:///watch'}},'SNIFFPAGE'],
    [{urls:[{url:page,isSniffer:true},{url:'/other',isSniffer:true}]},'SNIFFMULTI']
]) {
    const notice = await run('const getVideoPlayUrl=()=>('+JSON.stringify(response)+')','player','part',
        {_uzPage:permitted,_uzDiagnostic:true})
    assert.deepEqual(notice,{state:issue==='SNIFFUA'?'uzBrowser':'uzPageBlocked',issue})
}
const direct = JSON.parse((await staticResult({sniffer:{url:page},urls:['/clip.m3u8']})).result)
assert.equal(direct.parse,0)
assert.deepEqual(direct.url.map(it=>it.url),['https://example.org/clip.m3u8'])
assert.equal(direct.uzStaticPage,undefined)
console.log('UZ video adapter offline checks passed')
