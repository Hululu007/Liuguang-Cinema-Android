// Loopback-only, generated media. No arbitrary files, upstreams or user credentials.
import http from "node:http";
import { statSync, createReadStream } from "node:fs";
import { extname, resolve } from "node:path";
import { setTimeout as pause } from "node:timers/promises";

const root = resolve(process.argv[2]);
const hfr = process.argv[3] === "--hfr";
const port = hfr ? 41793 : 41791;
const mime = {".mp4":"video/mp4",".mp3":"audio/mpeg",".m3u8":"application/vnd.apple.mpegurl",".ts":"video/mp2t",
              ".mpd":"application/dash+xml",".m4s":"video/iso.segment"};
const sessions = new Map();
const format = hfr
    ? /^\/(normal|burst|scarce)\/([a-z0-9]{1,24})\/(hfr\.m3u8|v(?:480|720|1080|1440)(?:\.m3u8|_\d{3}\.ts))$/
    : /^\/(normal|drop|deny|broken|hold|shape|offline|radio|window|splice|dav)\/([a-z0-9]{1,24})\/(stats|cinema\.mp4|long(?:\.m3u8|_\d{3}\.ts)|silent\.mp4|song\.mp3|master\.m3u8|v(?:240|480|720)(?:\.m3u8|_\d{3}\.ts)|dash\.mpd|(?:init|chunk)-stream\d+(?:-\d+)?\.m4s)$/;

async function respond(req,res) {
    const parsed = new URL(req.url,"http://localhost/");
    const dav = !hfr && parsed.pathname.match(/^\/dav\/([a-z0-9]{1,24})\/(cinema\.mp4|stats)?$/);
    if (dav && !parsed.search) {
        if (req.headers.authorization !== "Basic "+Buffer.from("cinema:qa").toString("base64"))
            return res.writeHead(401).end();
        if (req.method === "PROPFIND" && !dav[2] && req.headers.depth === "1") {
            req.resume();
            const size = statSync(resolve(root,"cinema.mp4")).size;
            res.writeHead(207,{"Content-Type":"application/xml; charset=utf-8"});
            return res.end('<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:">'+
                '<d:response><d:href>/dav/'+dav[1]+'/cinema.mp4</d:href><d:propstat><d:prop>'+
                '<d:displayname>cinema.mp4</d:displayname><d:getcontentlength>'+size+'</d:getcontentlength>'+
                '</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>');
        }
        if (req.method === "GET" && dav[2] === "stats") {
            const metrics = sessions.get(dav[1])?.dav;
            if (!metrics) return res.writeHead(404).end();
            res.writeHead(200,{"Content-Type":"application/json"});
            return res.end(JSON.stringify(metrics));
        }
    }
    const match = parsed.pathname.match(format);
    if (match?.[1] === "dav" && !dav) return res.writeHead(404).end();
    if (!["HEAD","GET"].includes(req.method) || !match || parsed.search) return res.writeHead(404).end();
    const [,mode,id,file] = match;
    if (!sessions.has(id)) {
        if (sessions.size >= 256) sessions.clear();
        sessions.set(id,{ start: Date.now(), failures: 0 });
    }
    const session = sessions.get(id);
    if (mode === "broken") {
        res.writeHead(200,{"Content-Type":"video/mp4","Content-Length":"8192"});
        return res.end(Buffer.alloc(8192,0x5a));
    }
    if (mode === "splice") {
        if (file === "stats") {
            res.writeHead(200,{"Content-Type":"application/json","Cache-Control":"no-store"});
            return res.end(JSON.stringify({manifests:session.manifests??0, requested:session.requested??[]}));
        }
        if (file === "long.m3u8") {
            session.manifests = (session.manifests??0)+1;
            const lines=["#EXTM3U","#EXT-X-VERSION:3","#EXT-X-TARGETDURATION:4","#EXT-X-PLAYLIST-TYPE:VOD"];
            for (let i=0;i<12;i++) {
                if (i===0 || i===2) lines.push("#EXT-X-CUE-OUT:4");
                lines.push("#EXTINF:4,","long_"+String(i).padStart(3,"0")+".ts");
                if (i===0 || i===2) lines.push("#EXT-X-CUE-IN");
            }
            res.writeHead(200,{"Content-Type":mime[".m3u8"],"Cache-Control":"no-store"});
            return res.end([...lines,"#EXT-X-ENDLIST",""].join("\n"));
        }
        const index=file.match(/^long_(\d{3})\.ts$/);
        if (!index || Number(index[1])>=12) return res.writeHead(404).end();
        const requested=session.requested??=[];
        if (requested.length<64) requested.push(Number(index[1]));
    } else if (file==="stats") return res.writeHead(404).end();
    const time = () => (Date.now()-session.start)/1000;
    const info = statSync(resolve(root,file));
    const range = req.headers.range?.match(/^bytes=(\d+)-(\d*)$/);
    if (mode === "window") {
        // A catalog labels this rolling playlist as a movie. The oldest
        // advertised chunk already expired at the CDN when we got the index.
        const first = Math.floor(time()/4);
        if (file === "long.m3u8") {
            const slots = Array.from({length:7},(_,i)=>"#EXTINF:4,\nlong_"+String(first+i).padStart(3,"0")+".ts");
            const playlist = ["#EXTM3U","#EXT-X-VERSION:3","#EXT-X-TARGETDURATION:4",
                "#EXT-X-MEDIA-SEQUENCE:"+first,...slots,""].join("\n");
            res.writeHead(200,{"Content-Type":mime[".m3u8"],"Cache-Control":"no-store"});
            return res.end(req.method === "HEAD" ? "" : playlist);
        }
        const chunk = file.match(/^long_(\d+)\.ts$/);
        if (!chunk) return res.writeHead(404).end();
        if (Number(chunk[1]) <= first) return res.writeHead(410).end();
    }
    if (mode === "radio") {
        if (file !== "song.mp3" || range) return res.writeHead(416).end();
        res.writeHead(200,{"Content-Type":"audio/mpeg","icy-br":"128","icy-name":"test","Cache-Control":"no-store"});
        if (req.method === "HEAD") return res.end();
        const audio = createReadStream(resolve(root,file),{highWaterMark:40960});
        res.on("close",()=>audio.destroy());
        let count = 0;
        for await (const block of audio) {
            if (res.destroyed) break;
            res.write(block);
            // Later chunks arrive ahead of playback. Only the first pause
            // is longer than the audio delivered before it.
            await pause(count++ === 0 ? 3950 : 1250);
        }
        if (!res.destroyed) res.end();
        return;
    }
    const start = range ? Number(range[1]) : 0;
    const end = range && range[2] ? Math.min(Number(range[2]),info.size-1) : info.size-1;
    const refused = mode === "deny" || mode === "offline" && time() > 10;
    const unavailable = mode === "drop" && session.failures++ < 2;
    let status = refused ? 403 : unavailable ? 503 : start > end ? 416 : range ? 206 : 200;
    console.log([id,time().toFixed(3),mode,file,status,start,end].join(" "));
    if (status >= 400) return res.writeHead(status).end();
    if (mode === "hold") await pause(6500);
    if (mode === "dav") {
        res.setHeader("ETag",'"cinema-qa-'+info.size+'"');
        const state = session.dav ??= {active:0,peak:0,reads:0,slices:0,bytes:0};
        state.peak = Math.max(state.peak,++state.active);
        state.reads++;
        if (range && range[2]) state.slices++;
        res.on("close",()=>{state.active--});
        await pause(70);
    }
    if (res.destroyed) return;
    res.setHeader("Content-Type",mime[extname(file)]);
    res.setHeader("Accept-Ranges","bytes");
    res.setHeader("Cache-Control","no-store");
    if (range) res.setHeader("Content-Range","bytes "+start+"-"+end+"/"+info.size);
    res.setHeader("Content-Length",end-start+1);
    res.writeHead(status);
    if (req.method === "HEAD") return res.end();
    const data = createReadStream(resolve(root,file),{start,end,highWaterMark:hfr || mode === "dav" ? 32768 : 8192});
    res.on("close",()=>data.destroy());
    if (mode === "dav") {
        // Bound throughput per upstream request to expose sequential vs. parallel reads.
        for await (const block of data) {
            await pause(42);
            if (res.destroyed) return;
            session.dav.bytes += block.length;
            res.write(block);
        }
        return res.end();
    }
    if (!["shape","burst","scarce"].includes(mode) || !file.endsWith(".ts")) {
        data.on("error",()=>res.destroy());
        return data.pipe(res);
    }
    for await (const chunk of data) {
        if (res.destroyed) break;
        // 550 kbps for 14 s, 5 Mbps for 16 s, then 520 kbps and recovery.
        const t = time();
        // Burst mode has sufficient mean throughput with repeated shallow outages.
        // Scarce mode forces a real downshift and later recovers. Account for
        // elapsed I/O and timer rounding without crediting idle time as traffic.
        const bits = mode === "burst" ? (t % 9 < 2.2 ? 1200000 : 22500000) :
            mode === "scarce" ? (t < 4 ? 15800000 : t < 21 ? 600000 : 20400000) :
            t < 14 ? 550000 : t < 30 ? 5000000 : t < 52 ? 520000 : 4000000;
        if (hfr) {
            const now = Date.now();
            session.due = Math.max(session.due ?? now, now-5) + chunk.length*8000/bits;
            const delay = session.due-now;
            if (delay >= 1) await pause(delay);
        } else await pause(chunk.length*8000/bits);
        res.write(chunk);
    }
    res.end();
}

const server = http.createServer((req,res)=>respond(req,res).catch(()=>{
    if (!res.headersSent) res.writeHead(404);
    res.end();
}));
server.listen(port,"127.0.0.1",()=>console.log("Ready "+port));
