// A deterministic HTTP repository for disposable emulators. No third-party catalog, login or remote requests.
import http from 'node:http'
import {readFileSync,existsSync} from 'node:fs'
import {setTimeout as delay} from 'node:timers/promises'

const url = "http://10.0.2.2:41792"
const counts = {search:0,detail:0,play:0,broken:0,wrong:0,repository:0,browse:0}
const names = ["海的尽头是灯塔","最后一场放映","黎明渡口","城市之光","星际环游","林间漫步","蓝色夏日","飞越山脊",
    "月光列车","风吹过山谷的每一天 · 从南到北的旅程","你好，深蓝","天空与岛屿"]
const art = ["theatre.webp","projector.webp","coast.svg","metro.svg","orbit.svg","grove.svg","lagoon.svg","ridge.svg"]
const genres = ["电影","剧集","动画","纪录片","综艺","音乐"]
const classes = genres.map((name,i)=>({type_id:String(i+1), type_name:name}))
const filters = [{key:"year",name:"年份",value:[{n:"全部",v:""},...["2026","2025","2024","2023","2022"].map(v=>({n:v,v}))]},
    {key:"area",name:"地区",value:[{n:"全部",v:""},...["中国","英国","法国","日本"].map(v=>({n:v,v}))]}]
const config = {name:"流光测试仓", sites:["星海片库","银幕精选","延迟目录","空目录","失效目录","无图站点"].map((name,i)=>
    ({key:"local-"+i,name,type:1,api:url+"/cms/"+i,searchable:[0,1].includes(i)?1:0,filterable:1,changeable:1})),
    lives:[{name:"放映测试",type:0,url:url+"/live.m3u"}]}
function film(id,site,params) {
    const n = id-1
    const i = (n+site*3)%names.length
    const pic = site === 5 || n%12===11 ? "" : url+"/poster/"+i
    const data = {vod_id:String(id),vod_name:n<12?names[i]:names[i]+" "+(1+Math.floor(n/12)),vod_pic:pic,vod_pic_slide:pic,
        vod_year:params.get("year")||String(2026-((site===1 && i!==3 ? i : n)%4)),vod_area:params.get("area")||"中国",vod_score:(9.3-(n%12)*.2).toFixed(1),
        vod_actor:"沈星河，许晴川，唐林",vod_director:"程风",type_name:genres[n%genres.length],
        vod_remarks:n%3===0?"4K":n%3===1?"全 12 集":"高清",
        vod_content:"每到日落，守塔人会在海岬为远航的人放一场电影。一封迟来的信，让沉寂的放映室再次亮起。"}
    if (params.has("ids") || (params.has("wd") && site===0 && n===0)) {
        data.vod_play_from="蓝光原画$$$流畅线路$$$备用线路"
        data.vod_play_url=["cinema.mp4","master.m3u8","dash.mpd"].map((file,k)=>Array.from({length:id===10?1000:36},
            (_,j)=>"第"+(j+1)+"集$http://10.0.2.2:41791/normal/f"+id+"x"+j+"x"+k+"/"+file).join("#")).join("$$$")
    }
    return data
}
async function serve(req,res) {
    const {pathname,searchParams:p}=new URL(req.url,url)
    const send=(data,type="application/json; charset=utf-8",status=200)=> {
        res.writeHead(status,{"content-type":type,"cache-control":"no-store"})
        res.end(data)
    }
    if (pathname==="/slow-box.json") { await delay(1250); return send(JSON.stringify(config)) }
    if (pathname==="/box.json") { counts.repository++; return send(JSON.stringify(config)) }
    if (pathname==="/counts") return send(JSON.stringify(counts))
    if (pathname==="/media/404.mp4" || pathname==="/media/403.mp4") {
        counts.broken++
        return send("test media unavailable","text/plain",pathname.includes("404") ? 404 : 403)
    }
    if (pathname==="/type4") {
        if (p.get("extend")!=="站点 4 + /" || p.get("seed")!=="value") return send("bad extension","text/plain",400)
        if (p.has("play")) {
            const episode = p.get("play")
            if (episode==="never-request-this") counts.wrong++
            if (p.get("flag")==="首选" && (episode==="bad404" || episode==="bad403")) {
                counts.play++
                return send(JSON.stringify({parse:0,url:url+"/media/"+episode.slice(3)+".mp4",header:{"X-First-Only":"unused"}}))
            }
            if (p.get("flag")==="空地址" && episode==="missing2") {
                counts.play++
                return send(JSON.stringify({parse:0,url:"",header:{"X-Empty":"unused"}}))
            }
            if (p.get("flag")!=="剧场" || !["ep_1 +& /","ep_2 +& /"].includes(episode)) return send("bad parameters","text/plain",400)
            counts.play++
            if (episode.startsWith("ep_1")) await delay(380)
            const address="http://10.0.2.2:41791/normal/t4"+episode[3]+"/"
            const result=episode[3]==="2"?["高清原画",address+"cinema.mp4","节省流量",address+"v240.m3u8"]:address+"cinema.mp4"
            return send(JSON.stringify({parse:0,url:result,
                header:{"User-Agent":"Cinema test","Cookie":"not-to-forward"}}))
        }
        if (p.has("t")) {
            if (!p.has("ext") || JSON.parse(Buffer.from(p.get("ext"),"base64").toString()).year!=="2026")
                return send("bad filter","text/plain",400)
        }
        const movie={vod_name:"示例剧场",vod_year:"2026",vod_id:"T4-1",
            vod_play_list:[{from:"剧场",urls:[{name:"第1集",url:"ep_1 +& /"},{name:"第2集",url:"ep_2 +& /"}]}]}
        return send(JSON.stringify({data:{list:[movie],classes:[{id:"1",name:"电影"}]}}))
    }
    if (pathname==="/foreign") {
        if (!p.has("ids")) return send(JSON.stringify({list:[],class:classes}))
        counts.wrong++
        const id = p.get("ac")==="detail" ? p.get("ids") : 5
        return send(JSON.stringify({list:[film(Number(id),0,p)]}))
    }
    if (pathname==="/playprefix") {
        if (p.get("vid")!=="标识 &+址") return send("bad identifier","text/plain",400)
        return send(JSON.stringify({data:{url:"http://10.0.2.2:41791/normal/prefix/cinema.mp4"}}))
    }
    const stations = ["流光剧场","环球旅行","人文纪实","古典放映厅","影视原声","今日焦点","户外运动","奇趣动画","海岸电台"]
    const programmes = ["蓝色星球","漫游南极","在路上","经典电影展映","深夜留声机","今日世界","环岛骑行","森林故事","日落时分"]
    if (pathname==="/live.m3u") {
        const m3u = stations.flatMap((name,i)=>["master.m3u8","cinema.mp4"].map((file,j)=>
            '#EXTINF:-1 tvg-id="channel'+i+'" group-title="'+["影视","纪录","纪录","影视","音乐","资讯","体育","少儿","音乐"][i]+'",'+name+
            '\nhttp://10.0.2.2:41791/normal/live'+i+j+'/'+file))
        return send('#EXTM3U x-tvg-url="'+url+'/epg.xml"\n'+ m3u.join("\n")+"\n","application/vnd.apple.mpegurl")
    }
    if (pathname==="/epg.xml") {
        function stamp(ms) { return new Date(ms).toISOString().replace(/\D/g,"").slice(0,14)+" +0000" }
        const listings = stations.flatMap((_,i)=> Array.from({length:18},(_,n)=>{
            const start = Math.floor(Date.now()/60000)*60000+(n-5)*30*60000-(5+i*2)*60000
            return '<programme channel="channel'+i+'" start="'+stamp(start)+'" stop="'+stamp(start+1800000)+'"><title>'+
                programmes[(i+n+4)%programmes.length]+'</title></programme>'
        }))
        return send('<tv>'+listings.join("")+'</tv>',"application/xml; charset=utf-8")
    }
    if (/^\/poster\/\d{1,2}$/.test(pathname)) {
        const i=Number(pathname.split("/")[2])
        const file = new URL("../app/src/main/assets/scenes/"+art[i%art.length],import.meta.url)
        const custom = new URL("../qa-private/posters/"+i+".webp",import.meta.url)
        const img = existsSync(custom) ? custom : file
        return send(readFileSync(img),img.pathname.endsWith(".svg")?"image/svg+xml":"image/webp")
    }
    if (!/^\/cms\/[0-5]$/.test(pathname)) return send("","text/plain",404)
    const site=Number(pathname.at(-1)), pg=Number(p.get("pg")||1)
    if (site===2) await delay(3500)
    if (site===4) return send("","text/plain",503)
    const folder=(id,name)=>({vod_id:"folder-"+id,vod_name:name,vod_tag:"folder"})
    if (site===1 && p.get("wd")==="目录指令测试") {
        counts.search++
        return send(JSON.stringify({page:1,pagecount:1,list:[
            {vod_id:"0",vod_name:"显示提示",action:{type:"msg",msg:"来自模拟站点的提示"}},
            {vod_id:"0",vod_name:"受限操作",action:url+"/forbidden"},
            {vod_id:"folder-a",vod_name:"同名条目",cate:{land:true}},
            {vod_id:"folder-a",vod_name:"同名条目"}
        ]}))
    }
    if (site===1 && p.get("wd")==="目录测试") {
        counts.search++
        return send(JSON.stringify({page:1,pagecount:1,list:[folder("a","目录测试")]}))
    }
    const branch=p.get("t")
    if (site===1 && branch?.startsWith("folder-")) {
        counts.browse++
        if (branch==="folder-slow") await delay(1350)
        const list=branch==="folder-a"?[folder("b","子目录"),folder("slow","延时目录")]:
            branch==="folder-b"?(pg===1?[film(2,site,p)]:[film(2,site,p),film(3,site,p)]):
            [folder("a","返回父目录")]
        return send(JSON.stringify({page:pg,pagecount:branch==="folder-b"?2:1,list}))
    }
    const ids=p.has("ids")?[Number(p.get("ids"))]:Array.from({length:12},(_,i)=>1+i+12*(pg-1))
    if (!p.has("wd") && !p.has("ids")) counts.browse++
    if (p.has("wd")) counts.search++
    if (p.has("ids")) counts.detail++
    let list=site===3?[]:ids.map(id=>film(id,site,p))
    if (p.has("wd")) list=list.filter(f=>f.vod_name.includes(p.get("wd")))
    const pagecount=site===3||p.has("ids")?1:3
    console.log(JSON.stringify({site,pg,count:list.length,op:p.get("ac"),category:p.get("t"),search:p.has("wd")}))
    send(JSON.stringify({class:classes,filters:Object.fromEntries(classes.map(row=>[row.type_id,filters])),page:pg,pagecount,total:pagecount*12,list}))
}
http.createServer((req,res)=>serve(req,res).catch(()=>{res.statusCode=500;res.end()})).listen(41792,"127.0.0.1")
