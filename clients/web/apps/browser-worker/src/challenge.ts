// 根据主文档和导航响应等待验证状态稳定，保留时间将已确认的挑战返回宿主。
import type {Page,Response} from 'playwright';
import {responseChallenge} from '@hentai-park/source-host';
import {toAbortError} from '@hentai-park/source-contract';
import {clickChallengeCheckbox} from './challenge-input.js';

export const challengeFailure=(code:string,stage:string)=>Object.assign(new Error('Site verification did not complete'),{code,retryable:false,details:{reason:code==='BLOCKED'?'FIREWALL_BLOCKED':'SITE_CHALLENGE',stage}});

/** Poll observable page state; navigation/context replacement is not proof of completion. */
export async function waitForChallenge(page:Page,response:()=>Response|undefined,signal:AbortSignal,stage:string,deadline:number,challengeDeadlineAt?:number):Promise<void>{
  let challenged=false,navigations=0,lastUrl='',stable='',stableSince=0,attempts=0,lastInput=0,lastScan=0;
  for(;;){
    if(signal.aborted)throw toAbortError(signal);
    if(Date.now()>=deadline)throw challengeFailure(challenged?'CLOUDFLARE':'TIMEOUT',stage);
    try{
      const current=await page.evaluate(()=>({url:location.href,body:document.documentElement?.outerHTML??'',generation:performance.timeOrigin,ready:document.readyState}));
      const navigation=response();
      if(navigation&&current.url===navigation.url()){
        const code=responseChallenge({status:navigation.status(),headers:await navigation.allHeaders(),body:current.body});
        if(code==='BLOCKED')throw challengeFailure(code,stage);
        // 只在当前页面确实需要验证时给上下文清理和跨进程回传留一秒。
        // 普通页面和已完成验证的页面沿用原时限。
        if(code && challengeDeadlineAt!==undefined && Date.now()>=challengeDeadlineAt-1000)throw challengeFailure(code,stage);
        if(code){challenged=true;const key=current.url+':'+current.generation;if(key!==lastUrl){lastUrl=key;if(++navigations>4)throw challengeFailure('CLOUDFLARE',stage);}stable='';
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
