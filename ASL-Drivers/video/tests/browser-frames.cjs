// Local-only visual QA. Use the already running acceptance browser, no preferences.
const fs = require('node:fs')
const path = require('node:path')
const http = require('node:http')
const { spawn, execFile, execFileSync } = require('node:child_process')
const serial = process.env.ANDROID_SERIAL, pkg = "dev.asl.ng.acceptance"
const output = process.env.NG_TRACE_DIR
if (!serial || !output || !fs.statSync(output).isDirectory())
  throw Error("Set ANDROID_SERIAL and NG_TRACE_DIR to the test tablet and an output directory")
const [browser, tag, port, endpoint=""] = process.argv.slice(2)
if (!["chrome","firefox"].includes(browser) || !/^[a-z0-9-]+$/.test(tag) || !/^\d+$/.test(port)) throw Error("args")
const ff = browser === "firefox"
if (!ff && !/^\/devtools\/browser\/[a-fA-F0-9-]+$/.test(endpoint)) throw Error("missing CDP endpoint")
const prefix = path.join(output, browser+'-'+tag)
for (const suffix of ['.json','.pftrace','.sf.json']) {
  if (fs.existsSync(prefix+suffix)) throw Error("Use a new measurement tag")
}
const clips = require('./local-clips.json')
const local = process.env.NG_LOCAL_VIDEO
if (local && !Object.hasOwn(clips,local)) throw Error("unknown video")
const spec = clips[local || '720p30']
const distribution = process.env.NG_VIDEO_DISTRO || 'ubuntu'
if (!['ubuntu','debian','fedora'].includes(distribution)) throw Error("unknown test space")
const guest = distribution === 'ubuntu' ? 'files/ubuntu-root-51' : 'files/ng-'+distribution
const root = distribution === 'ubuntu' ? "/home/ngfusionqa/ng10-video/" : "/home/nguserqa/ng10-video/"
const clip = local ? null : fs.readFileSync(path.resolve(__dirname,'../../../ASL-Runtime-NG/archive/ASL2-retired/build/asl2-chromium-acceptance-h264.mp4'))
const sha = spec.sha
if(!local && sha!==require('node:crypto').createHash('sha256').update(clip).digest("hex")) throw Error("wrong clip")
const wait = n => new Promise(r=>setTimeout(r,n))
const adb = (...a)=>execFileSync('adb',['-s',serial,'shell',...a],{encoding:'utf8'}).trim()
const assertForeground = () => {
  const top = adb('dumpsys window windows | grep mCurrentFocus= | head -1') || adb('dumpsys activity activities | grep topResumedActivity | head -1')
  if (adb('getprop','ro.product.model')!=='M367FC' || !top.includes(pkg+'/') || !top.includes('Fusion')) throw Error("not acceptance foreground")
}
const server = http.createServer((req,res) => {
  if(req.method==='GET' && req.url==='/qa-3c4bc0cb.html'){
    res.writeHead(200,{'Content-Type':'text/html; charset=utf-8','Cache-Control':'no-store'})
    res.end('<!DOCTYPE html><meta charset="utf-8"><title>NG 3c4bc0cb</title><style>body{background:#151929;color:#fff;margin:0;font-family:sans-serif;display:grid;place-items:center;height:100vh}video{width:100vw;height:100vh;object-fit:contain}canvas{width:100vw;height:100vh}</style><video muted playsinline preload="auto" src="/ng51-3c4bc0cb.mp4"></video>');return
  }
  if(req.url!=="/ng51-3c4bc0cb.mp4"||!["GET","HEAD"].includes(req.method)){res.writeHead(404);res.end();return}
  const m=/^bytes=(\d+)-(\d*)$/.exec(req.headers.range||"")
  const a=m?Number(m[1]):0,z=Math.min(m?.[2]?Number(m[2]):clip.length-1,clip.length-1)
  if(!(a>=0&&a<=z)){res.writeHead(416);res.end();return}
  const h={"Content-Type":"video/mp4","Content-Length":z-a+1,"Accept-Ranges":"bytes","Cache-Control":"no-store"}
  if(m)h["Content-Range"]="bytes "+a+"-"+z+"/"+clip.length
  res.writeHead(m?206:200,h);res.end(req.method==="HEAD"?undefined:clip.subarray(a,z+1))
})
function trace(ms) {
  const child=spawn('adb',['-s',serial,'shell','-T','perfetto','--txt','-c','-','-o','-','|','base64'])
  const chunks=[], errors=[]
  child.stderr.on('data',s=>errors.push(s))
  child.stdout.on('data',s=>chunks.push(s))
  child.stdin.end('buffers { size_kb: 16384 fill_policy: RING_BUFFER }\ndata_sources { config { name: "android.surfaceflinger.frametimeline" } }\nduration_ms: '+ms+'\n')
  return new Promise(resolve=>child.on('close',code=>{
    const buf=Buffer.from(Buffer.concat(chunks).toString('ascii'),'base64')
    if(code||buf[0]!==10){console.warn("trace failed",Buffer.concat(errors).toString().slice(-220));resolve(false);return}
    fs.writeFileSync(prefix+'.pftrace',buf); console.log("trace bytes",buf.length);resolve(true)
  }))
}
function sampleSurface(){
  const lines = adb("dumpsys SurfaceFlinger --list | grep 'SurfaceView.*dev.asl.ng.acceptance.*FusionActivity.*BLAST'")
  const layer = lines.match(/RequestedLayerState\{([a-f0-9]+ SurfaceView\[dev\.asl\.ng\.acceptance\/dev\.asl\.ng\.FusionActivity\]\(BLAST\)#\d+) /)?.[1]
  if(!layer || lines.split('\n').length!==1)throw Error('ambiguous surface')
  const points=[]
  let running=true,busy=false
  async function loop(){
    if(!running)return
    if(!busy) {
      busy=true
      execFile("adb",["-s",serial,"shell","dumpsys SurfaceFlinger --latency '"+layer+"'"],{encoding:"utf8",timeout:2000},(err,raw)=>{
        busy=false
        if(err)console.warn("surface sample missed")
        else {
          const rows=raw.trim().split(/\r?\n/).map(x=>x.trim().split(/\s+/))
          const period=Number(rows.shift()[0])
          const frames=rows.filter(l=>l.length===3&&l.every(x=>/^\d+$/.test(x))&&l[1]!=='0'&&l[1]!=='9223372036854775807')
          points.push({period,frames})
        }
      })
    }
    if(running)setTimeout(loop,460)
  }
  loop()
  return async()=>{running=false;while(busy)await wait(80);console.log("layer",layer,"snapshots",points.length);fs.writeFileSync(prefix+'.sf.json',JSON.stringify({layer,points}))}
}
function startTrial(spec,local){
  const v=document.querySelector('video')
  if(!v||v.duration!==spec.duration||document.hidden||v.videoWidth!==spec.width||v.videoHeight!==spec.height||!v.paused) return JSON.stringify(['not ready',v?.duration,document.hidden,v?.readyState,v?.videoWidth,v?.error?.message])
  const now=()=>performance.timeOrigin+performance.now()
  const q=window.ngResult={state:'playing',start:now(),origin:performance.timeOrigin,geometry:[innerWidth,innerHeight,devicePixelRatio],video:[],animation:[],hidden:0}
  document.addEventListener('visibilitychange',()=>{if(document.hidden)q.hidden++})
  v.addEventListener('error',()=>{q.state='decode error';q.error=v.error?.message})
  q.samples=[]
  q.waits=[]
  v.addEventListener('waiting',()=>q.waits.push([now(),v.currentTime,v.readyState]))
  const sample=()=>{
    const p=v.getVideoPlaybackQuality()
    q.samples.push([now(),v.currentTime,p.totalVideoFrames,p.droppedVideoFrames,v.readyState])
  }
  if(local) {
    sample() // Record anything the browser counted during preload.
    v.addEventListener('timeupdate',sample)
    v.addEventListener('ended',()=>v.removeEventListener('timeupdate',sample),{once:true})
  }
  const draw=(t,meta)=>{
    q.video.push([t,meta.presentationTime,meta.expectedDisplayTime,meta.mediaTime,meta.presentedFrames,meta.processingDuration])
    if(q.state==='playing')v.requestVideoFrameCallback(draw)
  }
  if(v.requestVideoFrameCallback)v.requestVideoFrameCallback(draw)
  v.onended=()=>{
    q.end=now()
    const quality=v.getVideoPlaybackQuality()
    q.quality = {total:quality.totalVideoFrames,dropped:quality.droppedVideoFrames,decoded:v.mozDecodedFrames??v.webkitDecodedFrameCount,presented:v.mozPresentedFrames,painted:v.mozPaintedFrames,time:v.currentTime}
    if(local){sample();q.state='done';return}
    q.state='animating'
    const cv=document.createElement('canvas');cv.width=1280;cv.height=720
    v.replaceWith(cv)
    const c=cv.getContext('2d',{alpha:false})
    if(!c){q.state='missing canvas';return}
    c.fillStyle='#171f34';c.fillRect(0,0,1280,720)
    c.font='bold 36px sans-serif';c.fillStyle='#f3f8ff';c.fillText('NG    /    rAF   ·   1280 × 720',60,96)
    const frame=t=>{
      q.animation.push([t,performance.now()])
      const dt=(t-q.animation[0][0])/1000
      c.fillStyle='#171f34';c.fillRect(0,120,1280,600)
      for(let k=0;k<3;k++) {
        const y=208+k*160
        c.fillStyle='#254462';c.fillRect(0,y-2,1280,4)
        c.fillStyle=['#50efbe','#4ac4ff','#ffac64'][k]
        for(let x=(dt*960/(1<<k))%640-640;x<1280;x+=640) {c.beginPath();c.arc(x,y,43,0,Math.PI*2);c.fill()}
      }
      if(dt<13)requestAnimationFrame(frame)
      else q.state='done'
    }
    requestAnimationFrame(frame)
  }
  v.muted=true
  v.play().catch(e=>{q.state="error "+e.message})
  return 'ok'
}
const info={distribution}, media = []
let endOwnSession
async function main(){
  assertForeground()
  const pid=adb('pidof',pkg+':fusion')
  if(!/^\d+$/.test(pid)) throw Error('ambiguous session')
  console.log(browser,tag,pid)
  if (local) {
    const actual=adb('run-as',pkg,'sha256sum',guest+root+local+'.mp4')
    if(actual.split(/\s/)[0]!==sha)throw Error("unexpected local file")
  } else await new Promise((r,j)=>{server.once("error",j);server.listen(45119,"127.0.0.1",r)})
  const ws=new WebSocket('ws://127.0.0.1:'+port+(ff?'/session':endpoint)), pending=new Map()
  let seq=0,ctx,s
  ws.onmessage=({data})=>{
    const m=JSON.parse(data)
    if(m.id)pending.get(m.id)?.(m.result??m)
    if(m.method==='Media.playerPropertiesChanged')media.push(...m.params.properties.filter(e=>/VideoDecoder|Resolution/.test(e.name)))
  }
  await new Promise((r,j)=>{ws.onopen=r;ws.onerror=j})
  const send=(method,params={},sessionId)=>new Promise((r,j)=>{
    const id=++seq
    const timer=setTimeout(()=>{pending.delete(id);j(Error('timeout '+method))},9400)
    pending.set(id,m=>{clearTimeout(timer);pending.delete(id);if(m.error)j(Error(method+' '+JSON.stringify(m).slice(0,145)));else r(m)})
    ws.send(JSON.stringify({id,method,params,sessionId}))
  })
  const get=async expression=> {
    const m=await (ff?send("script.evaluate",{target:{context:ctx},expression,awaitPromise:true}):send('Runtime.evaluate',{expression,returnByValue:true,userGesture:true},s))
    if(m.exceptionDetails)throw Error(JSON.stringify(m.exceptionDetails).slice(0,220))
    return m.result?.value
  }
  const url=local?'file://'+root+'qa.html':'http://127.0.0.1:45119/qa-3c4bc0cb.html'
  const qa=u=>local?u===url:[url,"file:///tmp/ng-scope-158/acceptance.mp4","file:///home/ngfusionqa/ng6-video-3c4bc0cb/acceptance.mp4"].includes(u)
  if(ff) {
    const session=await send("session.new",{capabilities:{alwaysMatch:{}}})
    if (!session.sessionId) throw Error('BiDi session missing')
    endOwnSession=()=>send("session.end")
    info.version=session.capabilities.browserVersion
    if(info.version!=='161.0')throw Error("not FF161")
    ctx=(await send("browsingContext.getTree")).contexts.find(t=>qa(t.url))?.context
    if(!ctx)throw Error('not local QA')
    if(!local)await send('browsingContext.navigate',{context:ctx,url,wait:'none'})
  }else {
    info.version=(await send('Browser.getVersion')).product
    if(!info.version?.startsWith("Chrome/158."))throw Error("not Chrome158")
    const gpu=(await send('SystemInfo.getInfo')).gpu
    info.gpu=[gpu.auxAttributes.sandboxed,gpu.auxAttributes.glRenderer,gpu.featureStatus.gpu_compositing,gpu.featureStatus.video_decode]
    const qaTarget=(await send("Target.getTargets")).targetInfos.find(t=>qa(t.url))
    if(!qaTarget) throw Error('not local QA')
    s=(await send('Target.attachToTarget',{targetId:qaTarget.targetId,flatten:true})).sessionId
    await send('Media.enable',{},s)
    if(!local)await send('Page.navigate',{url},s)
  }
  if(local){
    const src='file://'+root+local+'.mp4'
    if(process.env.NG_VIDEO_FULLSCREEN==='1' && !await get('!!document.fullscreenElement')){
      // A new Wayland toplevel can be visible before it has keyboard focus.
      // Activate the exact local test tab before requesting a user gesture.
      if (ff && !await get('document.hasFocus()')) {
        await send('browsingContext.activate',{context:ctx})
        await wait(350)
        if (!await get('document.hasFocus()')) {
          if (!await get('location.href==='+JSON.stringify(url)+' && !document.hidden && document.title==="NG video test"'))
            throw Error("local QA page not visible")
          assertForeground()
          adb('input','tap','1150','960')
          await wait(400)
        }
        if (!await get('document.hasFocus()')) throw Error('local QA page did not acquire focus')
      }
      await get('document.addEventListener("click",()=>document.documentElement.requestFullscreen().then(()=>window.ngFull="entered",e=>window.ngFull=e.message),{once:true});true')
      if(ff){
        await send("input.performActions",{context:ctx,actions:[{type:"pointer",id:"qa",parameters:{pointerType:"mouse"},
          actions:[{type:"pointerMove",x:160,y:170,duration:1},{type:"pointerDown",button:0},{type:"pointerUp",button:0}]}]})
        await send("input.releaseActions",{context:ctx})
      }else{
        await send("Page.bringToFront",{},s)
        for (const type of ['mousePressed','mouseReleased'])
          await send('Input.dispatchMouseEvent',{type,x:160,y:170,button:'left',clickCount:1},s)
      }
      await wait(3600)
      if(!await get('!!document.fullscreenElement'))throw Error("fullscreen request failed: "+await get('JSON.stringify([window.ngFull,document.fullscreenEnabled,document.hasFocus(),innerHeight])'))
    }
    info.fullscreen=await get('!!document.fullscreenElement')
    await get('document.querySelector("video").src='+JSON.stringify(src))
  }
  for(let i=0;i<18;i++){
    await wait(600)
    if(await get('location.href==="'+url+'" && document.querySelector("video")?.readyState>=2'))break
  }
  const captured=trace(local?spec.duration*1000+7500:34000)
  const finishSurface=sampleSurface()
  await wait(1150)
  const trial=await get('('+startTrial.toString()+')('+JSON.stringify(spec)+','+Boolean(local)+')')
  console.log(info, trial)
  if(trial!=='ok')throw Error("test load failed")
  const visual = local && process.env.NG_VIDEO_VISUAL==='1'
  if(visual) {
    await wait(2900)
    assertForeground()
    if(!await get('!document.hidden && document.querySelector("video").currentTime > 0'))throw Error("no QA video")
    fs.writeFileSync(prefix+'-visual.png',execFileSync('adb',['-s',serial,'exec-out','screencap','-p'],{maxBuffer:32<<20}))
    info.diagnosticScreenshot=true
  }
  await wait(local?spec.duration*1000+200-(visual?2900:0):29000)
  for(let i=0;i<10;i++){
    if(await get('window.ngResult?.state')==='done')break
    await wait(500)
  }
  const result=JSON.parse(await get('JSON.stringify(window.ngResult)'))
  await finishSurface()
  const recorded=await captured
  assertForeground()
  if(pid!==adb('pidof',pkg+':fusion')) throw Error('foreground process changed')
  if(local && info.fullscreen!==await get('!!document.fullscreenElement'))throw Error('fullscreen changed during playback')
  if(!ff) {
    const gpu=(await send('SystemInfo.getInfo')).gpu
    info.gpuAfter=[gpu.auxAttributes.sandboxed,gpu.auxAttributes.glRenderer,gpu.featureStatus.gpu_compositing,gpu.featureStatus.video_decode]
  }
  fs.writeFileSync(prefix+'.json',JSON.stringify({info,media,sha,pid,result,local}))
  const {animation:a,video:v}=result
  if(endOwnSession) {
    const end=endOwnSession
    endOwnSession=undefined
    await end()
  }
  ws.close()
  if(!local)server.close()
  if(!recorded || result.state!=='done' || (!local && a.length<2) || result.hidden ||
     result.quality?.total!==spec.fps*spec.duration || result.quality.time!==spec.duration)
      throw Error("Invalid measurement: "+JSON.stringify({recorded,state:result.state,error:result.error,
        samples:v.length,frames:a.length,hidden:result.hidden,quality:result.quality}))
  console.log("H264",result.quality,"wall",result.end-result.start,"rVFC",v.length,"rAF",a.length,a.length?(a.length-1)*1000/(a.at(-1)[0]-a[0][0]):null,"hidden",result.hidden,"geometry",result.geometry,"media",media.slice(-4))
}
setTimeout(()=>process.exit(2),75000)
main().then(()=>process.exit(0)).catch(async e=>{
  console.error(e.stack)
  // Firefox keeps the BiDi session if a failed measurement only closes WS.
  if(endOwnSession) await endOwnSession().catch(err=>console.error(err.message))
  process.exit(1)
})
