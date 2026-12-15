// 从上游响应区分挑战页、明确封禁和普通页面，供原生网络和受控浏览器共用。
/** The baseline recognises challenge pages, not arbitrary scripts in successful API responses. */
export function firewallPage(body:string):boolean {
  if(!body.includes('cf-error-details'))return false;
  const plain=body.slice(0,65536).replace(/<[^>]+>/g,' ');
  return /you have been blocked|why have i been blocked|error(?:\s+code)?[\s:]*10(?:0[69]|20)\b/i.test(plain);
}
export function embeddedTurnstileHtml(body:string):boolean {
  const sample=body.slice(0,65536);
  if(!/challenges\.cloudflare\.com\/turnstile|\bcf-turnstile\b|name\s*=\s*["']cf-turnstile-response["']/i.test(sample))return false;
  if(/<(?:article|video|audio)\b/i.test(sample))return false;
  if((sample.match(/<a\b[^>]*\bhref\s*=/gi)?.length??0)>=25)return false;
  const plain=sample.replace(/<(?:script|style)\b[^>]*>[\s\S]*?<\/(?:script|style)>/gi,' ').replace(/<[^>]+>/g,' ').replace(/\s+/g,' ').trim();
  return plain.length<1500;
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
  const isHtml=/text\/html/i.test(headers['content-type']??'');
  // 200 也可能是挑战文档或极简内嵌 Turnstile 拦截页；普通页面侧边组件由 embeddedTurnstileHtml 排除。
  if(native&&![403,429,503].includes(status)){
    if(headers['cf-mitigated']==='challenge'||(isHtml &&
      (/(?:window\.)?_cf_chl_opt\s*=|<form\b[^>]*\bid=["']challenge-form["']|\bid=["']cf-challenge-running["']/i.test(body.slice(0,65536)) ||
        embeddedTurnstileHtml(body))))return 'CLOUDFLARE';
    return;
  }
  if(status===403&&(!native||/cloudflare/i.test(headers.server??''))&&firewallPage(body))return 'BLOCKED';
  if(headers['cf-mitigated']==='challenge'||(!native||/cloudflare/i.test(headers.server??''))&&challengePage(native?body.slice(0,4096):body))return 'CLOUDFLARE';
  if(isHtml&&embeddedTurnstileHtml(body))return 'CLOUDFLARE';
}
