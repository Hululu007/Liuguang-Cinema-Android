// Loopback-only, generated media. No arbitrary files, upstreams or user credentials.
import http from "node:http";
import { statSync, createReadStream } from "node:fs";
import { extname, resolve } from "node:path";
import { setTimeout as pause } from "node:timers/promises";

const root = resolve(process.argv[2]);
const port = 41791;
const mime = {".mp4":"video/mp4",".mp3":"audio/mpeg",".m3u8":"application/vnd.apple.mpegurl",".ts":"video/mp2t",
              ".mpd":"application/dash+xml",".m4s":"video/iso.segment"};
const sessions = new Map();
const format = /^\/(normal|drop|deny|hold|shape|offline)\/([a-z0-9]{1,24})\/(cinema\.mp4|long(?:\.m3u8|_\d{3}\.ts)|silent\.mp4|song\.mp3|master\.m3u8|v(?:240|480|720)(?:\.m3u8|_\d{3}\.ts)|dash\.mpd|(?:init|chunk)-stream\d+(?:-\d+)?\.m4s)$/;

async function respond(req,res) {
    const parsed = new URL(req.url,"http://localhost/");
    const match = parsed.pathname.match(format);
    if (!["HEAD","GET"].includes(req.method) || !match || parsed.search) return res.writeHead(404).end();
    const [,mode,id,file] = match;
    if (!sessions.has(id)) {
        if (sessions.size >= 256) sessions.clear();
        sessions.set(id,{ start: Date.now(), failures: 0 });
    }
    const session = sessions.get(id);
    const time = () => (Date.now()-session.start)/1000;
    const info = statSync(resolve(root,file));
    const range = req.headers.range?.match(/^bytes=(\d+)-(\d*)$/);
    const start = range ? Number(range[1]) : 0;
    const end = range && range[2] ? Math.min(Number(range[2]),info.size-1) : info.size-1;
    const refused = mode === "deny" || mode === "offline" && time() > 10;
    const unavailable = mode === "drop" && session.failures++ < 2;
    let status = refused ? 403 : unavailable ? 503 : start > end ? 416 : range ? 206 : 200;
    console.log([id,time().toFixed(3),mode,file,status,start,end].join(" "));
    if (status >= 400) return res.writeHead(status).end();
    if (mode === "hold") await pause(6500);
    if (res.destroyed) return;
    res.setHeader("Content-Type",mime[extname(file)]);
    res.setHeader("Accept-Ranges","bytes");
    res.setHeader("Cache-Control","no-store");
    if (range) res.setHeader("Content-Range","bytes "+start+"-"+end+"/"+info.size);
    res.setHeader("Content-Length",end-start+1);
    res.writeHead(status);
    if (req.method === "HEAD") return res.end();
    const data = createReadStream(resolve(root,file),{start,end,highWaterMark:8192});
    res.on("close",()=>data.destroy());
    if (mode !== "shape" || !file.endsWith(".ts")) {
        data.on("error",()=>res.destroy());
        return data.pipe(res);
    }
    for await (const chunk of data) {
        if (res.destroyed) break;
        // 550 kbps for 14 s, 5 Mbps for 16 s, then 520 kbps and recovery.
        const t = time();
        const bits = t < 14 ? 550000 : t < 30 ? 5000000 : t < 52 ? 520000 : 4000000;
        await pause(chunk.length*8000/bits);
        res.write(chunk);
    }
    res.end();
}

const server = http.createServer((req,res)=>respond(req,res).catch(()=>{
    if (!res.headersSent) res.writeHead(404);
    res.end();
}));
server.listen(port,"127.0.0.1",()=>console.log("Ready "+port));
