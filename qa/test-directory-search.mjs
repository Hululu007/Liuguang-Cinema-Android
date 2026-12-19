// The same pure JS transport bridge that runs inside AndroidX JavaScriptSandbox.
// No network, filesystem fixtures, archive code or credentials.
import assert from 'node:assert/strict'
import '../app/src/main/assets/directory/Selectors.js'
import '../app/src/main/assets/directory/Rules.js'
import '../app/src/main/assets/directory/Directory.js'
const job={key:'test',op:'search',value:'星 空&A+',page:3,filters:{}}
async function run(main) {
    lgStart({...job,main})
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
console.log('Directory search and lazy room checks passed.')
