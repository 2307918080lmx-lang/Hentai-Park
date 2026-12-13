import { assertSupportedNode } from './node-version.mjs';
import { writeSync } from 'node:fs';

function fatal() {
  try { writeSync(2, 'event=runtime.crash code=INTERNAL_ERROR\n'); }
  finally { process.exit(1); }
}
process.once('uncaughtException', fatal);
process.once('unhandledRejection', fatal);

async function start() {
  assertSupportedNode();
  const {createRuntime}=await import('./runtime.mjs');
  const runtime=await createRuntime();
  let address;try{address=await runtime.listen();}catch(error){await runtime.close();throw error;}
  console.log(`HentaiPark Web is ready\nOpen in your browser: ${address}\nKeep this console open while using the service.\nLocal unlock credential: instance.key in the configured data directory.`);
  let closing=false;const close=async()=>{if(closing)return;closing=true;try{await runtime.close();process.exitCode=0;}catch{process.exitCode=1;}};
  process.on('SIGINT',close);process.on('SIGTERM',close);
  if(process.platform==='win32'&&process.argv.includes('--open-browser')){
    const {spawn}=await import('node:child_process');
    const opener=spawn('explorer.exe',[address],{stdio:'ignore',windowsHide:true});
    opener.on('error',()=>console.error(`Could not open the browser automatically. Open ${address} manually.`));
    opener.unref();
  }
  if(process.argv.includes('--windows-launcher')){
    const {createInterface}=await import('node:readline');
    const commands=createInterface({input:process.stdin});
    const shutdown=()=>{commands.close();process.stdin.destroy();void close();};
    commands.on('line',line=>{if(line==='shutdown')shutdown();});
    process.stdin.on('end',shutdown);
  }
}
try { await start(); }
catch (error) {
  const code = /^WEB_DATA_KEY_[A-Z_]+$/.test(error?.message) ? error.message : 'INITIALIZATION_FAILURE';
  writeSync(2, 'event=runtime.startFailed code=' + code + '\n');
  process.exitCode=1;
}
