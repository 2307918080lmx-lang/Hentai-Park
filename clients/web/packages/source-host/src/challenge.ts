// 从上游响应区分挑战页、明确封禁和普通页面，供原生网络和受控浏览器共用。
/** The baseline recognises challenge pages, not arbitrary scripts in successful API responses. */
export function firewallPage(body:string):boolean {
  return body.includes('cf-error-details')&&/you have been blocked|why have i been blocked|error code:?\s*10(?:0[69]|20)\b/i.test(body);
}
export function challengePage(body:string):boolean {
  if(firewallPage(body))return false;
  const title=/<title[^>]*>([^<]*)<\/title>/i.exec(body)?.[1]??'';
  return /^\s*(?:Just a moment|Attention Required)\b/i.test(title)||
    /cloudflare/i.test(body)&&/^\s*(?:请稍候|請稍候|请稍等|請稍等|しばらくお待ちください|잠시만 기다리세요|Un momento|Einen Moment|Один момент|لحظة واحدة)(?:[\s.…!！]|$)/i.test(title)||
    /(?:window\.)?_cf_chl_opt\s*=|id\s*=\s*["'](?:challenge-form|cf-challenge-running)["']/i.test(body)||
    !body.includes('<')&&/^\s*(?:Just a moment|Attention Required)\b/i.test(body);
}
export function responseChallenge(response:{status:number;headers:Record<string,string>;body:string},native=false):'BLOCKED'|'CLOUDFLARE'|undefined {
  const {status,headers,body}=response;
  // 认证与付费状态由原业务处理，即使页面含有验证组件也不发起人工重读。
  if(status===401 || status===402)return;
  // 200 也可能是挑战文档。与共享运行时使用相同的强特征，不能仅凭标题或嵌入的验证脚本判定。
  if(native&&![403,429,503].includes(status)){
    if(headers['cf-mitigated']==='challenge'||(/text\/html/i.test(headers['content-type']??'') &&
      /(?:window\.)?_cf_chl_opt\s*=|<form\b[^>]*\bid=["']challenge-form["']/i.test(body.slice(0,65536))))return 'CLOUDFLARE';
    return;
  }
  if(status===403&&(!native||/cloudflare/i.test(headers.server??''))&&firewallPage(body))return 'BLOCKED';
  if(headers['cf-mitigated']==='challenge'||(!native||/cloudflare/i.test(headers.server??''))&&challengePage(native?body.slice(0,4096):body))return 'CLOUDFLARE';
}
