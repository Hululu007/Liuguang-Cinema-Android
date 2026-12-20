// Closed diagnostic vocabulary. All scripts and HTTP replies are synthetic.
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
async function run(body,debug=true) {
    const main = 'async function getVideoDetail(){'+body+'}'
    lgStart({main,op:'detail',value:'work',key:'fixture',uzHome:'https://example.org',uzVideo:101,_uzDiagnostic:debug})
    return state()
}
for (const [error,issue] of [
    ['TypeError: node.children is not a function','CHILD'],
    ['TypeError: selector.next is not a function','NEXT'],
    ['TypeError: unexpected_private_method is not a function','NOTFN'],
    ["Cannot read properties of undefined (reading 'private')",'UNDEF'],
    ["Cannot read properties of undefined (reading 'href')",'URL'],
    ["Cannot read properties of null (reading 'src')",'URL'],
    ["Cannot read property 'getAttribute' of undefined",'ATTRREAD'],
    ["TypeError: item.getAttribute is not a function",'ATTRCALL'],
    ["TypeError: item.attr is not a function",'ATTRCALL'],
    ["Cannot read property 'data' of undefined",'ATTRDATA'],
    ["TypeError: Cannot read property 'attribs' of undefined",'ATTR'],
    ["Cannot read properties of undefined (reading 'children')",'CHILD'],
    ["Cannot read properties of null (reading '17')",'LIST'],
    ['ReferenceError: URL is not defined','URL'],
    ['ReferenceError: private_identifier is not defined','REF'],
    ['SyntaxError: Unexpected token < in JSON at position 0','JSON'],
    ['server refused this operation','UPSTREAM']
]) {
    const raw = JSON.stringify({error:error+' https://example.org/private?token=hidden',data:[]})
    assert.deepEqual(await run('return '+raw),{state:'uzRejected',issue})
    assert.deepEqual(await run('return '+raw,false),{state:'uzRejected'})
}
for (const [body,issue] of [
    ['toast("hidden")','TOAST'],['sendMessage("hidden")','MESSAGE'],
    ['await req("/api",{method:"DELETE"})','METHOD'],
    ['await req("/api",{responseType:"stream"})','OPTIONS'],
    ['cheerio.load("<p>x</p>")("p").html("set")','DOM']
]) assert.deepEqual(await run(body),{state:'uzUnsupported',issue})
assert.deepEqual(await run('throw {kind:"arbitrary private",issue:"private"}'),{state:'error'})
assert.deepEqual(await run('throw {kind:"uzRejected",uzIssue:"private"}'),{state:'uzRejected'})
assert.deepEqual(await run('throw new TypeError("node.map is not a function")'),{state:'type',issue:'MAP'})
for (const [body,issue] of [
    ['cheerio.load("empty")("a")[0].attribs','NOHTML'],
    ['cheerio.load("<p>x</p>")("a")[0].attribs','ATTRMISS'],
    ['parse("<p>x</p>").querySelector("a").getAttribute("href")','ATTRMISS'],
    ['cheerio.load("<a>x</a>")("a").get(2).attribs','ATTRINDEX'],
    ['cheerio.load("<a>x</a>")("a")[1].attribs','ATTRNODE'],
    ['({}).node.getAttribute("href")','ATTRREAD'],
    ['({}).getAttribute("href")','ATTRCALL'],
    ['({}).body.data','ATTRDATA'],
    ['cheerio.load("<a></a>")("a")[0].children[0].data','DATACHILD']
]) {
    assert.deepEqual(await run(body),{state:'type',issue})
    const caught = 'try{'+body+'}catch(e){return {error:e.message}}'
    assert.deepEqual(await run(caught),{state:'uzRejected',issue})
    assert.deepEqual(await run(caught,false),{state:'uzRejected'})
}
for (const [name,issue] of [['URL','URL'],['URLSearchParams','URL'],['TextEncoder','BUFFER'],['private_identifier','REF']]) {
    const main = 'throw new ReferenceError('+JSON.stringify(name+' is not defined')+')'
    for (const debug of [true,false]) {
        lgStart({main,op:'home',key:'fixture',uzVideo:101,_uzDiagnostic:debug})
        assert.deepEqual(await state(),debug ? {state:'reference',issue} : {state:'reference'})
    }
}
const query = await run('const r=await req("/detail");return {error:r.error,data:null}')
assert.equal(query.state,'get')
lgSupply({code:403,content:'secret',headers:{}})
assert.deepEqual(await state(),{state:'uzRejected',issue:'UPSTREAM'})
console.log('UZ diagnostics offline checks passed')
