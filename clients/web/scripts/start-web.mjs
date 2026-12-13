import { assertSupportedNode } from './node-version.mjs';
import { writeSync } from 'node:fs';

function fatal() {
  try { writeSync(2, 'event=runtime.crash code=INTERNAL_ERROR\n'); }
  finally { process.exit(1); }
}
process.once('uncaughtException', fatal);
process.once('unhandledRejection', fatal);

function startFailed(code) {
  writeSync(2, `event=runtime.startFailed code=${code}\n`);
  process.exitCode = 1;
}

async function start() {
  assertSupportedNode();
  const { createRuntime, SessionConfigError } = await import('./runtime.mjs');
  let runtime;
  try {
    runtime = await createRuntime();
  } catch (error) {
    if (error instanceof SessionConfigError) return startFailed(error.code);
    throw error;
  }
  let address;
  try {
    const bound = await runtime.listen();
    address = runtime.external?.origin ?? bound;
  } catch (error) {
    await runtime.close();
    throw error;
  }
  if (runtime.mode === 'server') {
    const target = runtime.external ? 'WEB_ALLOWED_ORIGIN' : 'the private IP and published port';
    console.log(`HentaiPark Web is ready. Open ${target} and sign in with AUTH_TOKEN.`);
    if (runtime.external?.protocol !== 'https:') {
      console.warn('HTTP sends credentials and sessions in cleartext. Use only on a trusted private network.');
    }
  } else {
    console.log(`HentaiPark Web is ready\nOpen in your browser: ${address}\nKeep this console open while using the service.\nLocal unlock credential: instance.key in the configured data directory.`);
  }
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
  startFailed(code);
}
