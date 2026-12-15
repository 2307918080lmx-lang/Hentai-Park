// 根据主文档和导航响应等待验证状态稳定，保留时间将已确认的挑战返回宿主。
import type {Page,Response} from 'playwright';
import {responseChallenge} from '@hentai-park/source-host';
import {toAbortError} from '@hentai-park/source-contract';
import {clickChallengeCheckbox} from './challenge-input.js';

export const challengeFailure=(code:string,stage:string)=>Object.assign(new Error('Site verification did not complete'),{code,retryable:false,details:{reason:code==='BLOCKED'?'FIREWALL_BLOCKED':'SITE_CHALLENGE',stage}});

/** Poll observable page state; navigation/context replacement is not proof of completion. */
export async function waitForChallenge(page:Page,response:()=>Response|undefined,signal:AbortSignal,stage:string,deadline:number,challengeDeadlineAt?:number):Promise<void>{
  let challenged=false,navigations=0,lastUrl='',stable='',stableSince=0,attempts=0,lastInput=0,lastScan=0,embeddedSince=0;
  for(;;){
    if(signal.aborted)throw toAbortError(signal);
    if(Date.now()>=deadline)throw challengeFailure(challenged?'CLOUDFLARE':'TIMEOUT',stage);
    try{
      const current=await page.evaluate(()=>{
        const body=document.documentElement?.outerHTML??'';
        const tsSel='iframe[src^="https://challenges.cloudflare.com/"], .cf-turnstile, input[name="cf-turnstile-response"]';
        const hasTs=/challenges\.cloudflare\.com\/turnstile|\bcf-turnstile\b|name\s*=\s*["']cf-turnstile-response["']/i.test(body)||!!document.querySelector(tsSel);
        let embeddedTurnstile=false;
        if(hasTs){
          const widgets=Array.from(document.querySelectorAll(tsSel));
          const visible=(el:Element)=>{
            if(el.tagName==='INPUT'&&(el as HTMLInputElement).type==='hidden')return true;
            if(el.closest('[hidden]')||(el as HTMLElement).style?.display==='none')return false;
            const style=getComputedStyle(el);
            return style.display!=='none'&&style.visibility!=='hidden'&&Number(style.opacity)!==0;
          };
          const anyVisible=widgets.length===0||widgets.some(visible);
          const text=(document.body?.innerText||document.body?.textContent||'').replace(/\s+/g,' ').trim();
          embeddedTurnstile=anyVisible&&text.length<1500&&document.querySelectorAll('article, video, audio').length===0&&document.querySelectorAll('a[href]').length<25;
        }
        return {url:location.href,body,generation:performance.timeOrigin,ready:document.readyState,embeddedTurnstile};
      });
      const navigation=response();
      if(navigation&&current.url===navigation.url()){
        const headers=await navigation.allHeaders();
        const baseCode=responseChallenge({status:navigation.status(),headers,body:current.body});
        const code=baseCode??(current.embeddedTurnstile?'CLOUDFLARE':undefined);
        if(code==='BLOCKED')throw challengeFailure(code,stage);
        // 只在当前页面确实需要验证时给上下文清理和跨进程回传留一秒。
        // 普通页面和已完成验证的页面沿用原时限。
        if(code && challengeDeadlineAt!==undefined && Date.now()>=challengeDeadlineAt-1000)throw challengeFailure(code,stage);
        if(code){
          challenged=true;
          if(current.embeddedTurnstile&&!baseCode){
            if(!embeddedSince)embeddedSince=Date.now();
            if(Date.now()-embeddedSince>=10000)throw challengeFailure('CLOUDFLARE',stage);
          }
          const key=current.url+':'+current.generation;if(key!==lastUrl){lastUrl=key;if(++navigations>4)throw challengeFailure('CLOUDFLARE',stage);}stable='';
          if(attempts<3&&Date.now()-lastInput>=8000&&Date.now()-lastScan>=500){lastScan=Date.now();if(await clickChallengeCheckbox(page,current.url,current.generation,signal)){attempts++;lastInput=Date.now();}}
        }
        else if(!challenged)return;
        else if(navigation.status()>=400)throw challengeFailure('HTTP',stage);
        else if(current.ready!=='loading'&&current.body.length>0){const key=current.url+':'+current.generation+':'+current.body;if(key!==stable){stable=key;stableSince=Date.now();}else if(Date.now()-stableSince>=500)return;}
      }
    }catch(error){if(error&&typeof error==='object'&&'code'in error)throw error;if(!(error instanceof Error)||!/Execution context was destroyed|Cannot find context/i.test(error.message))throw error;}
    await new Promise<void>((resolve,reject)=>{const done=()=>{clearTimeout(timer);signal.removeEventListener('abort',cancel);resolve();},cancel=()=>{clearTimeout(timer);signal.removeEventListener('abort',cancel);reject(toAbortError(signal));},timer=setTimeout(done,100);signal.addEventListener('abort',cancel,{once:true});if(signal.aborted)cancel();});
  }
}
