// The same pure JS transport bridge that runs inside AndroidX JavaScriptSandbox.
// No network, filesystem fixtures, archive code or credentials.
import assert from 'node:assert/strict'
import '../app/src/main/assets/directory/Selectors.js'
import '../app/src/main/assets/directory/Modules.js'
import '../app/src/main/assets/directory/Rules.js'
import '../app/src/main/assets/directory/Directory.js'
const job={key:'test',op:'search',value:'星 空&A+',page:3,filters:{}}
async function run(main,extra={}) {
    lgStart({...job,...extra,main})
    await new Promise(resolve=>setImmediate(resolve))
    return JSON.parse(lgState())
}
const keyword=encodeURIComponent(job.value)
const search = (template,body='搜索:"json:list;name;picture;remarks;id"',opts='') =>
    'var rule={host:"https://example.org",searchUrl:'+JSON.stringify(template)+','+body+','+opts+'};'
const script = '搜索:function(){const [url,body]=input.split("#");rule_fetch_params.body=body;setResult(JSON.parse(post(url,rule_fetch_params)).list)}'
const expectPost=(state,url,body,contentType='application/x-www-form-urlencoded')=>{
    assert.equal(state.state,"get")
    assert.equal(state.url,url)
    assert.equal(state.method,"POST")
    assert.equal(state.body,body)
    const types=Object.entries(state.headers).filter(([k])=>k.toLowerCase()==='content-type')
    assert.equal(types.length,1)
    assert.equal(types[0][1],contentType)
}
const template='/find?lang=zh#wd=**&page=fypage;post'
for(const spec of [script,undefined]) {
    const result=await run(search(template,spec))
    expectPost(result,"https://example.org/find?lang=zh","wd="+keyword+"&page=3")
}
expectPost(await run(search('/query;v=2#q=**;post',script)),
    "https://example.org/query;v=2","q="+keyword)
expectPost(await run(search('/search#q=**;post',script,'headers:{"content-type":"text/plain"}')),
    "https://example.org/search","q="+keyword,'text/plain')
expectPost(await run(search('/json#{"kw":"**","page":fypage};postjson')),
    "https://example.org/json",JSON.stringify({kw:job.value,page:3}),'application/json')
const plain=await run(search('/feed;param=one?jump=https://media.example/two//&q=**'))
assert.equal(plain.method,"GET")
assert.equal(plain.url,"https://example.org/feed;param=one?jump=https://media.example/two//&q="+keyword)
await run(search('/feed?value=**#from=**;post'))
lgSupply({code:200,content:JSON.stringify({list:[{name:'星河',id:'42',picture:'https://example.org/img',remarks:'剧集'}]})})
await new Promise(resolve=>setImmediate(resolve))
const reply=JSON.parse(lgState())
assert.equal(reply.state,'done')
assert.equal(JSON.parse(reply.result).list[0].vod_name,'星河')
// Some lazy expressions format a numeric room regex as if it were
// arithmetic. It cannot match a plain /123 URL. Only repair that expression
// in the player, without retrying or mutating other user text.
async function lazy(source,value='https://example.org/4872') {
    lgStart({...job,op:'player',value,main:'var rule={host:"https://example.org",二级:"*",lazy:'+JSON.stringify('js:'+source)+'};'})
    await new Promise(resolve=>setImmediate(resolve))
    return JSON.parse(lgState())
}
const formatted=String.raw`const room = input.match(/\/ (\d + ) / )[1]; input={parse:0,url:"https://example.org/live/"+room+".flv"}`
const room=await lazy(formatted)
assert.equal(room.state,'done')
assert.equal(JSON.parse(room.result).url,'https://example.org/live/4872.flv')
assert.equal((await lazy(formatted,'https://example.org/abc')).state,'type')
const literal=await lazy('input={parse:0,msg:'+JSON.stringify(formatted)+'}')
assert.equal(JSON.parse(literal.result).msg,formatted)
for (const main of [
    'export default () => ({search:() => ({list:[{vod_id:"42",vod_name:"工厂"}]})})',
    'export default function(){return {search:() => ({list:[{vod_id:"42",vod_name:"工厂"}]})}}',
    'export default class {search(){return {list:[{vod_id:"42",vod_name:"工厂"}]}}}',
    'function __jsEvalReturn(){return {search:() => ({list:[{vod_id:"42",vod_name:"工厂"}]})}}'
]) {
    const state=await run(main)
    assert.equal(state.state,'done')
    assert.equal(JSON.parse(state.result).list[0].vod_name,'工厂')
}
assert.equal((await run('export default () => {throw new TypeError("factory failed")}')).state,'type')
async function answer(content,code=200,headers={}) {
    lgSupply({code,content,headers})
    await new Promise(resolve=>setImmediate(resolve))
    return JSON.parse(lgState())
}
const moduleScript=[
    'import {load as parser, Uri} from "assets://js/lib/cat.js";',
    'import {http as send} from "./http.js";',
    'async function find(key,quick,page){',
    'const result=send({url:"https://example.org/feed?x=1#local", method:"GET",',
    'params:{page},data:{key},header:{"X-Locale":"zh"},redirect:0});',
    'return {list:[{vod_name:parser(result.content)("p").text(),vod_id:result.statusCode,',
    'uri:typeof Uri}]};}',
    'export {find as searchContent};'
].join('\n')
const imported=await run(moduleScript)
assert.equal(imported.state,'get')
assert.equal(imported.url,'https://example.org/feed?x=1&page=3&key='+keyword)
assert.equal(imported.headers['X-Locale'],'zh')
assert.equal(imported.follow,false)
assert.equal(imported.body,'')
assert.deepEqual(JSON.parse((await answer('<p>远端结果</p>',206)).result).list,
    [{vod_name:'远端结果',vod_id:206,uri:'function'}])
for (const source of ['../http.js','https://example.org/lib.js','./unknown.js','assets://js/lib/../cat.js']) {
    assert.equal((await run('import ext from '+JSON.stringify(source)+';\nexport function search(){return {list:[]}}')).state,'module')
}
const nested=await run([
    'function homeContent(){return {msg:"ok",data:{class:[{type_id:"7"}],filters:{7:[]}}}}',
    'function homeVideoContent(){return {result:{videos:[{id:"9"}]}}}'
].join('\n'),{op:'home'})
assert.deepEqual(JSON.parse(nested.result),{msg:'ok',data:{class:[{type_id:'7'}],filters:{7:[]},list:[{id:'9'}]}})
assert.deepEqual(JSON.parse((await run('function home(){return [{id:1}]}',{op:'home'})).result),{list:[{id:1}]})
const menu=await run('function home(){return {action:"open",type:"menu"}} function homeVod(){throw Error()}',
    {op:'home'})
assert.deepEqual(JSON.parse(menu.result),{action:'open',type:'menu'})
const needLogin=await run('function home(){return {list:[],msg:"请先扫码登录"}} function homeVod(){throw Error()}',
    {op:'home'})
assert.deepEqual(JSON.parse(needLogin.result),{list:[],msg:'请先扫码登录'})
for (const [source,expected] of [
    [{data:JSON.stringify({result:{list:JSON.stringify([{vod_id:5}])}})}, {data:{result:{list:[{vod_id:5}]}}}],
    [{class:[],result:JSON.stringify({type:'menu',options:[{name:'A',action:'open'}]})},
        {class:[],result:{type:'menu',options:[{name:'A',action:'open'}]}}],
    [{data:{code:403,list:[]}}, {data:{code:403,list:[]}}],
    [{success:false}, {success:false}],
    [{status:'denied',list:[]}, {status:'denied',list:[]}]
]) {
    const single=await run('function home(){return '+JSON.stringify(source)+'} function homeVod(){throw Error()}',
        {op:'home'})
    assert.deepEqual(JSON.parse(single.result),expected)
}
const refusedExtra=await run('function home(){return {class:[{type_id:"c"}]}} '+
    'function homeVod(){return {result:{code:403,list:[{vod_id:"refused"}]}}}', {op:'home'})
assert.deepEqual(JSON.parse(refusedExtra.result),{class:[{type_id:'c'}]})
const player=await run('export function getPlay(flag,id){return "https://example.org/"+flag+"/"+id+".m3u8"}',
    {op:'player',flag:'main',id:'7'})
assert.deepEqual(JSON.parse(player.result),{parse:0,url:'https://example.org/main/7.m3u8'})
const binary=await run('function handleProxy(p){const r=req(p.url,{data:new Uint8Array([0,255]),buffer:1});'+
    'return [r.status,"video/mp2t",r.content,{"X-Test":r.headers.test}]}',
    {op:'proxy',params:{url:'https://example.org/seg'}})
assert.equal(binary.binary,true)
assert.equal(binary.buffer,1)
assert.equal(binary.body,'AP8=')
assert.deepEqual(JSON.parse((await answer('AP+A',206,{test:'ok'})).result),
    {status:206,contentType:'video/mp2t',headers:{'X-Test':'ok'},body:'AP+A',base64:true})
const expected=Buffer.alloc(2*1024*1024+17)
for(let i=0;i<expected.length;i++) expected[i]=(i*17+i%97)&255
for (const mode of [1,2]) {
    const query=await run('function proxy(){const r=req("https://example.org/video",{buffer:'+mode+'});'+
        'return {body:r.content,base64:true,status:206}}',{op:'proxy',_binaryProxy:true})
    assert.equal(query.buffer,mode)
    const staged=await answer(expected.toString('base64'),206)
    assert.equal(staged.state,'done')
    assert.equal(staged.proxyBytes,expected.length)
    assert.equal(JSON.parse(staged.result).body,'')
    const chunks=[]
    for(let offset=0;offset<expected.length;offset+=384*1024)
        chunks.push(Buffer.from(lgProxyPart(offset,Math.min(384*1024,expected.length-offset)),'base64'))
    assert.deepEqual(Buffer.concat(chunks),expected)
    assert.equal(lgProxyPart(1,3),'')
    assert.equal(lgProxyPart(0,384*1024+1),'')
}
const option=JSON.stringify(['test','taps'])
const action=await run('function action(value){local.set("taps",Number(local.get("taps"))+1);'+
    'const receipt=req("https://example.org/save",{json:{value}});'+
    'const status=req(receipt.content);return {type:"msg",msg:status.content}}',
    {op:'action',local:{[option]:'3'},value:'缓冲'})
expectPost(action,'https://example.org/save','{"value":"缓冲"}','application/json')
assert.equal(lgProxyPart(0,3),'')
const second=await answer('https://example.org/status')
assert.equal(second.url,'https://example.org/status')
assert.equal(second.method,'GET')
const saved=await answer('已保存')
assert.deepEqual(saved.local,{[option]:'4'})
assert.deepEqual(JSON.parse(saved.result),{type:'msg',msg:'已保存'})
// A changing nonce, even in a GET-based command, must never cause another transmission.
for (const [op,method,gesture] of [['action','GET',false],['detail','GET',true],['search','POST',false]]) {
    globalThis.directoryTestCounter=0
    try {
        const first=await run('function '+op+'(){try {req("https://example.org/send?n="+(++globalThis.directoryTestCounter),'+
            '{method:"'+method+'"})}catch(_){} return {list:[]}}',{op,_singleAttempt:gesture})
        assert.equal(first.state,'get')
        assert.equal((await answer('ok')).state,'changed')
    } finally { delete globalThis.directoryTestCounter }
}
console.log('Directory search, modules, catalog, actions, binary proxy and player checks passed.')
