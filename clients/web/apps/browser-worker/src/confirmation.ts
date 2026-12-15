import type {NetworkConfirmation} from '@hentai-park/source-contract';
import {toPluginError} from '@hentai-park/source-contract';
import type {Page,JSHandle} from 'playwright';

/** Prepare only declared fields, aligned with native/park-ffi/src/confirmation.js. The host clicks the returned exact element with navigation tracking. */
function confirmationAction({declaration,act}:{declaration:NetworkConfirmation;act:boolean}):{gate:boolean;ready:boolean;action?:HTMLElement} {
  const win=window as Window & {__parkConfirmationSubmitted?:boolean};
  const visible=(element:Element)=>{
    if(!element.isConnected||element.closest('[hidden]')||(element as HTMLElement).style?.display==='none')return false;
    const style=getComputedStyle(element);
    return element.getClientRects().length>0&&style.display!=='none'&&style.visibility!=='hidden'&&Number(style.opacity)!==0;
  };
  const gates=Array.from(document.querySelectorAll(declaration.selector)).filter(visible);
  const ready=!declaration.readySelector||Boolean(document.querySelector(declaration.readySelector));
  const unchanged={gate:gates.length>0,ready};
  if(!act||!gates.length||!declaration.auto||win.__parkConfirmationSubmitted)return unchanged;
  const auto=declaration.auto;
  const find=(selector:string,allowDisabled=false)=>Array.from(document.querySelectorAll(selector)).filter(element=>visible(element)&&(allowDisabled||!(element as HTMLInputElement).disabled)&&gates.some(gate=>gate.contains(element)));
  const sameOrigin=(address:string)=>{
    try{const url=new URL(address,document.baseURI);return url.protocol==='https:'&&url.origin===location.origin&&!url.username&&!url.password;}
    catch{return false;}
  };
  const safeHref=(raw:string|null|undefined)=>{
    if(!raw)return true;
    const trimmed=String(raw).trim();
    if(/^javascript:\s*(?:void\s*\(\s*0\s*\)|[A-Za-z_$][\w$]*\s*\(\s*\)\s*;?)\s*$/i.test(trimmed))return true;
    return sameOrigin(trimmed);
  };
  const safeForm=(form:HTMLFormElement)=>sameOrigin(form.action);
  const normalize=(text:unknown)=>String(text??'').replace(/\s+/g,' ').trim();
  const quiz=auto.questionnaire,rows=quiz?find(quiz.rowSelector):[];
  if(quiz&&rows.length){
    if(gates.length!==1||rows.length>32)return unchanged;
    const answers=quiz.answers.map(item=>({question:normalize(item.question),answer:normalize(item.answer)})).filter(item=>item.question);
    const choices:HTMLInputElement[]=[];let form:HTMLFormElement|null=null;
    for(const row of rows){
      const inputs=Array.from(row.querySelectorAll<HTMLInputElement>('input[type="radio"],input[type="checkbox"]')).filter(input=>visible(input)&&!input.disabled);
      if(!inputs.length)return unchanged;
      const first=inputs[0]!;
      const rowForm=row.closest('form')??first.form;
      if(!rowForm||(form&&form!==rowForm))return unchanged;
      form=rowForm;
      const candidates=new Set<string>();
      try{const range=document.createRange();range.setStart(row,0);range.setEndBefore(first);const before=normalize(range.toString());if(before)candidates.add(before);}catch{}
      row.querySelectorAll('*').forEach(el=>{if(!el.closest('label')&&!el.querySelector('input,select')){const t=normalize(el.textContent);if(t)candidates.add(t);}});
      let rowMinusLabels='';
      row.childNodes.forEach(node=>{
        if(node.nodeType===3)rowMinusLabels+=' '+(node.textContent??'');
        else if(node.nodeType===1&&!(node as Element).matches('label,select,input,button'))rowMinusLabels+=' '+(node.textContent??'');
      });
      const stripped=normalize(rowMinusLabels);if(stripped)candidates.add(stripped);
      const rowText=normalize(row.textContent);
      const matched=answers.filter(a=>candidates.has(a.question)||rowText.startsWith(a.question));
      if(matched.length!==1)return unchanged;
      const targetAns=matched[0]!.answer;
      const optionMatches=inputs.filter(input=>{
        const lbl=input.closest('label')||(input.id?row.querySelector(`label[for="${CSS.escape(input.id)}"]`):null);
        const texts:string[]=[];
        if(lbl)texts.push(normalize(lbl.textContent));
        if(input.nextSibling?.textContent)texts.push(normalize(input.nextSibling.textContent));
        if(!lbl&&!(input.nextSibling&&normalize(input.nextSibling.textContent))&&input.parentElement)texts.push(normalize(input.parentElement.textContent));
        return texts.some(text=>text===targetAns);
      });
      if(optionMatches.length!==1)return unchanged;
      choices.push(optionMatches[0]!);
    }
    const buttons=find(quiz.submitSelector,true).filter(element=>(element as HTMLButtonElement).form===form);
    if(!form||!safeForm(form)||buttons.length!==1)return unchanged;
    for(const choice of choices)if(!choice.checked)choice.click();if(choices.some(choice=>!choice.checked))return unchanged;
    const button=buttons[0] as HTMLButtonElement;
    if(button.disabled||button.getAttribute('aria-disabled')==='true'||(button.hasAttribute('formaction')&&!sameOrigin(button.formAction)))return unchanged;
    win.__parkConfirmationSubmitted=true;
    return {gate:true,ready,action:button};
  }
  const buttons=find(auto.clickSelector,true),checks=auto.checkSelector?find(auto.checkSelector):[];
  if(gates.length!==1||buttons.length!==1||auto.checkSelector&&(checks.length!==1||!(checks[0] instanceof HTMLInputElement)||checks[0].type!=='checkbox'))return unchanged;
  const birth=auto.birthDate;
  if(birth){
    const spec:Array<[string|undefined,string]>=birth.dateSelector?[[birth.dateSelector,'1999-12-31']]:[[birth.yearSelector,'1999'],[birth.monthSelector,'12'],[birth.daySelector,'31']];
    if(spec.some(([selector])=>!selector))return unchanged;const matches=spec.map(([selector])=>find(selector!));if(matches.some(items=>items.length!==1))return unchanged;
    const fields=matches.map(items=>items[0] as HTMLInputElement|HTMLSelectElement),form=fields[0]!.form;
    if(!form||!safeForm(form)||fields.some(field=>field.form!==form)||(buttons[0] as HTMLButtonElement).form!==form||checks.some(check=>(check as HTMLInputElement).form!==form))return unchanged;
    const allowedSet=new Set<Element>([...fields,...checks,buttons[0]!]);
    const unexpected=Array.from(form.elements).some(el=>!allowedSet.has(el)&&el.matches('input,select,textarea')&&(el as HTMLInputElement).type!=='hidden'&&(el as HTMLInputElement).type!=='submit'&&(el as HTMLInputElement).type!=='button');
    if(unexpected)return unchanged;
    const resolvedValues:string[]=[];
    for(let i=0;i<fields.length;i++){
      const field=fields[i]!,target=spec[i]![1];
      if(field instanceof HTMLSelectElement){
        const num=String(Number(target));
        const opt=Array.from(field.options).find(option=>!option.disabled&&(option.value===target||option.value===num||normalize(option.text)===target||normalize(option.text)===num));
        if(!opt)return unchanged;
        resolvedValues.push(opt.value);
      }else if(field instanceof HTMLInputElement){
        resolvedValues.push(target);
      }else return unchanged;
    }
    fields.forEach((field,index)=>{const prototype=field instanceof HTMLSelectElement?HTMLSelectElement.prototype:HTMLInputElement.prototype;Object.getOwnPropertyDescriptor(prototype,'value')!.set!.call(field,resolvedValues[index]!);field.dispatchEvent(new Event('input',{bubbles:true}));field.dispatchEvent(new Event('change',{bubbles:true}));});
  }
  for(const check of checks){const input=check as HTMLInputElement;if(!input.checked)input.click();if(!input.checked)return unchanged;}
  const button=buttons[0] as HTMLButtonElement & {href?:string};
  if(button.disabled||button.getAttribute('aria-disabled')==='true')return unchanged;
  if(button.form&&(!safeForm(button.form)||(button.hasAttribute('formaction')&&!sameOrigin(button.formAction))))return unchanged;
  if(button.href&&!safeHref(button.getAttribute('href')??button.href))return unchanged;
  win.__parkConfirmationSubmitted=true;
  return {gate:true,ready,action:button};
}

/** A navigation can destroy an evaluation context; that is a transport failure, never invalid plugin data. */
export function browserOperationError(error:unknown){
  if(error instanceof Error&&/Execution context was destroyed|Cannot find context|Target (?:page|closed)|(?:page|context|browser) has been closed|Failed to fetch|NetworkError when attempting to fetch/i.test(error.message))return toPluginError({code:'NETWORK',details:{reason:'RESPONSE_STREAM',transport:'browser'}});
  return toPluginError(error);
}

export async function confirmPage(page:Pick<Page,'evaluateHandle'|'waitForLoadState'>,declaration:NetworkConfirmation,act:boolean,timeout=20000):Promise<{gate:boolean;ready:boolean;acted:boolean;navigated:boolean}>{
  let prepared:JSHandle<ReturnType<typeof confirmationAction>>|undefined;
  try{
    prepared=await page.evaluateHandle(confirmationAction,{declaration,act});
    const state=await prepared.evaluate(value=>({gate:value.gate,ready:value.ready,documentId:performance.timeOrigin}));
    const property=await prepared.getProperty('action');
    try{const button=property.asElement();if(!button)return {gate:state.gate,ready:state.ready,acted:false,navigated:false};
      // ElementHandle.click waits for the navigation initiated by this one click. Never replay the action.
      await button.click({timeout});await page.waitForLoadState('domcontentloaded',{timeout});
      const current=await page.evaluateHandle(()=>performance.timeOrigin);try{return {gate:state.gate,ready:state.ready,acted:true,navigated:await current.jsonValue()!==state.documentId};}finally{await current.dispose();}
    }finally{await property.dispose();}
  }catch(error){throw browserOperationError(error);}
  finally{await prepared?.dispose();}
}
