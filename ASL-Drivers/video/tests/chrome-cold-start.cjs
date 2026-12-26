// Chrome cold-start acceptance. Connect only to this run's isolated local QA page.
const [distro, port, endpoint] = process.argv.slice(2)
const users = {ubuntu:'ngfusionqa', debian:'nguserqa', fedora:'nguserqa'}
if (!Object.hasOwn(users, distro) || !/^\d+$/.test(port) ||
    !/^\/devtools\/browser\/[a-f0-9-]+$/.test(endpoint)) throw Error('invalid QA target')
const root='file:///home/'+users[distro]+'/ng10-video/'
const url=root+'qa.html'
const paused = ms => new Promise(r=>setTimeout(r,ms))
async function run() {
  const ws=new WebSocket('ws://127.0.0.1:'+port+endpoint), pending=new Map()
  const media=new Set()
  let seq=0
  ws.onmessage=({data})=>{
    const m=JSON.parse(data)
    if(m.id) pending.get(m.id)?.(m)
    if(m.method==='Media.playerPropertiesChanged')
      for(const {name,value} of m.params.properties)
        if(name==='kVideoDecoderName')media.add(value)
  }
  await new Promise((resolve,reject)=>{ws.onopen=resolve;ws.onerror=reject})
  const send=(method,params={},sessionId)=>new Promise((resolve,reject)=>{
    const id=++seq
    const t=setTimeout(()=>{pending.delete(id);reject(Error("timeout "+method))},6000)
    pending.set(id,m=>{clearTimeout(t);pending.delete(id);m.error?reject(Error(method+' '+m.error.message)):resolve(m.result)})
    ws.send(JSON.stringify({id,method,params,sessionId}))
  })
  const version=(await send('Browser.getVersion')).product
  if(version!=='Chrome/158.0.8127.107')throw Error("unexpected version")
  let tab
  for(let i=0;i<40&&!tab;i++){
    tab=(await send("Target.getTargets")).targetInfos.find(t=>t.type==='page' && t.url===url)
    if(!tab)await paused(100)
  }
  if(!tab)throw Error('no QA page')
  const sid=(await send('Target.attachToTarget',{targetId:tab.targetId,flatten:true})).sessionId
  await send('Media.enable',{},sid)
  const evaluate=async expression=>{
    const r=await send('Runtime.evaluate',{expression,returnByValue:true,awaitPromise:true},sid)
    if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||'page error')
    return r.result.value
  }
  // The tab can advertise the destination before navigation has committed.
  // Do not play anything until the top-level context has the exact QA URL.
  let page
  for(let i=0;i<60&&!page;i++){
    try {
      page=await evaluate(`(() => {
        if (location.href!==${JSON.stringify(url)} || document.readyState!=='complete' ||
            document.hidden || !document.querySelector('video')) return null
        const paint=performance.getEntriesByName('first-paint')[0]?.startTime
        if (!paint) return null
        return {title:document.title,origin:performance.timeOrigin,paint,
          load:performance.getEntriesByType('navigation')[0]?.loadEventEnd,
          visible:!document.hidden,size:[innerWidth,innerHeight]}
      })()`)
    } catch(e) {
      if(!/context.*destroyed|Cannot find context|Inspected target navigated/i.test(e.message))throw e
    }
    if(!page)await paused(60)
  }
  if(page?.title!=='NG video test'|| !page.visible || Math.min(...page.size)<100)throw Error('QA document not visible')
  const frame=await evaluate('(async()=>{const v=document.querySelector("video");v.src='+JSON.stringify(root+'720p30.mp4')+';v.muted=true;await v.play();return new Promise(resolve=>v.requestVideoFrameCallback((_,f)=>{v.pause();resolve([f.width,f.height,v.getVideoPlaybackQuality().totalVideoFrames])}))})()')
  for(let i=0;i<10&&!media.size;i++)await paused(100)
  const gpu=(await send('SystemInfo.getInfo')).gpu
  const stats={distro,version,page,frame,decoders:[...media],sandboxed:gpu.auxAttributes.sandboxed,
    renderer:gpu.auxAttributes.glRenderer,composite:gpu.featureStatus.gpu_compositing,decode:gpu.featureStatus.video_decode}
  console.log(JSON.stringify(stats))
  if(!stats.sandboxed || !stats.renderer.includes('Mali-G2') || stats.composite!=='enabled' ||
    stats.decode!=='enabled' || frame[0]!==1280 || frame[1]!==720 || !media.has('VaapiVideoDecoder'))
    throw Error('incomplete graphics, sandbox or first frame')
  await send('Browser.close')
  ws.close()
}
setTimeout(()=>process.exit(2),18000)
run().then(()=>process.exit(0),e=>{console.error(e.message);process.exit(1)})
