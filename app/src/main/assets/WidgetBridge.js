// This bridge has no platform bindings. The host validates data leaving the isolated process.
const __pending = new Map(), __queue = [];
let __nextId = 0, __state = "running", __items = [];
let __memory = Object.create(null);
const module = {exports:{}}, exports = module.exports;
const console = {log(){},warn(){},error(){},info(){},debug(){}};
const __request = (method, url, data, options = {}) => new Promise((resolve,reject) => {
    if (__nextId >= 12) { reject(new Error("limit")); return; }
    const id = ++__nextId;
    __pending.set(id,{resolve,reject});
    __queue.push({id,method,url:String(url),data,headers:options.headers,params:options.params,
        decodable:options.decodable !== false});
});
function __reply(id, body, decodable) {
    const req = __pending.get(id);
    __pending.delete(id);
    if (!req) return "ignored";
    let data = body;
    if (decodable) try { data = JSON.parse(body); } catch (_) {}
    req.resolve({data,status:200,statusCode:200,text:body});
    return "ok";
}
const Widget = {
    i18n:x=>typeof x === "object" && x ? (x["zh-CN"] || x["zh-Hans"] || x.zh || x.default || Object.values(x)[0]) : x,
    http:{
        get:(url,options)=>__request("GET",url,null,options),
        post:(url,data,options)=>__request("POST",url,data,options),
        request:(o)=>__request(String(o.method||"GET").toUpperCase(),o.url,o.data,o)
    },
    storage:{
        get:k=>__memory[k], getAsync:async k=>__memory[k], set:(k,v)=>{__memory[k]=v;},
        remove:k=>{delete __memory[k];},clear:()=>{__memory=Object.create(null);},keys:()=>Object.keys(__memory)
    }
};
Widget.sharedCache = Widget.storage;
async function fetch(url,opts={}) {
    const r = await __request((opts.method||"GET").toUpperCase(),url,opts.body,opts);
    return {ok:true,status:200,json:async()=>JSON.parse(r.text),text:async()=>r.text};
}
function __invoke(fn, params, memory) {
    __memory = Object.assign(Object.create(null), memory);
    Promise.resolve().then(()=>fn(params)).then(out=>{
        for(let i=0;i<3 && out && !Array.isArray(out);i++) out=out.items||out.list||out.results||out.data;
        if (!Array.isArray(out)) throw new Error("invalid");
        __items=out.slice(0,150);
        __state="ready";
    }).catch(()=>{__state="failed";});
    return "ok";
}
function __read() { return JSON.stringify({state:__state, requests:__queue.splice(0),items:__items,memory:__memory}); }
