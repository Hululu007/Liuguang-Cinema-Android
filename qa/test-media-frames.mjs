// Evaluate only the app's built-in media-element probe, with an in-memory
// document. This does not load HTML, third-party scripts or a WebView.
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { runInNewContext } from 'node:vm'

const source = readFileSync(new URL('../app/src/main/java/cn/liuguang/cinema/catalog/WebSniffer.kt',import.meta.url),'utf8')
const probe = source.match(/private const val FIND_MEDIA = """([\s\S]*?)"""/)?.[1]
assert.ok(probe)
const base = 'https://player.example/page'
let touched = 0
function doc(url, form = false) {
    const controls = []
    const frames = []
    return {
        baseURI:url, location:new URL(url),
        defaultView:{innerWidth:640,innerHeight:480,
            getComputedStyle:()=>({display:'block',visibility:'visible',opacity:'1'})},
        querySelector:()=>form ? {} : null,
        querySelectorAll:selector=>selector==='iframe'?frames:controls,
        controls,frames
    }
}
function visible(ownerDocument, attributes = {}) {
    return {ownerDocument,hidden:false,parentElement:null,
        getAttribute:key=>attributes[key],hasAttribute:key=>Object.hasOwn(attributes,key),
        getClientRects:()=>[{}],getBoundingClientRect:()=>({width:200,height:100,top:0,bottom:100,left:0,right:200})}
}
function frame(parent, declared, url, sources, options = {}) {
    const child = doc(url,options.form)
    const element = visible(parent,{src:declared,...options.attributes})
    element.hidden = !!options.hidden
    Object.defineProperty(element,'contentDocument',{get() { touched++; return child }})
    for (const address of sources)
        child.controls.push({...visible(child,{'data-src':address}),tagName:'VIDEO'})
    parent.frames.push(element)
    return child
}
function scan(document) {
    const result = runInNewContext(probe, {document,location:document.location,URL,
        performance:{getEntriesByType:()=>[]}}, {timeout:1000})
    return JSON.parse(JSON.stringify(result))
}
const first = doc(base)
frame(first,'https://other.example/view','https://other.example/view',['/other.mp4'])
frame(first,'/login/player',base,['/login.mp4'])
frame(first,'/hidden',base,['/hidden.mp4'],{hidden:true})
frame(first,'/sandbox',base,['/sandbox.mp4'],{attributes:{sandbox:''}})
assert.deepEqual(scan(first)[4],[])
assert.equal(touched,0)
const second = doc(base)
frame(second,'/watch','https://player.example/auth/verify',['/auth.mp4'])
frame(second,'/form',base,['/form.mp4'],{form:true})
frame(second,'/redirect','https://other.example/watch',['/redirect.mp4'])
const player = frame(second,'/play','https://player.example/nested/player',
    ['https://other.example/wrong.mp4','stream.m3u8','?access_token=fixture','blob:skip'])
frame(player,'/deeper',base,['/deeper.mp4'])
frame(second,'/fifth',base,['/fifth.mp4'])
assert.deepEqual(scan(second)[4],[['https://player.example/play','https://player.example/nested/player',
    ['https://player.example/nested/stream.m3u8']]])
assert.equal(touched,4)
const many=doc(base)
frame(many,'/many',base,new Array(1000).fill('/clip.m4a'))
assert.equal(scan(many)[4][0][2].length,96)
console.log('Frame visibility, authentication boundaries, same-origin navigation, relative media and budgets passed.')
