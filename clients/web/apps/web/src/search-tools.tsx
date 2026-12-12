import {usePreferences} from './preferences.js';
import {useEffect,useRef,useState} from 'react';
import {request,api} from './api.js';
import {languageNames,t} from './i18n.js';
import {languages} from '@hentai-park/domain-model';
// 实例无痕状态可能先于偏好刷新，通过共享状态停止输入联想。
import {useSharedState} from './native.js';

/** 组合框和站内筛选共用授权。退出无痕或开启设置后，等下次输入再联网。 */
export function useSearchInputPrivacy(){
 const prefs=usePreferences();
 const {incognito}=useSharedState();
 const privateMode=incognito!==false||!prefs.ready||prefs.settings.incognito===true;
 const enabled=!privateMode&&prefs.settings.onlineSearchSuggestions===true;
 const [typed,setTyped]=useState(false);
 useEffect(()=>{if(!enabled)setTyped(false);},[enabled]);
 return {privateMode,allowSuggestions:enabled&&typed,recordInput:()=>setTyped(enabled)};
}
type Candidate={source:string;type:string;workId?:string;href?:string;url?:string};
export function SearchTools({keyword,source,navigate,search,requestSuggestions}:{keyword:string;source:string;navigate:(href:string)=>void;search:(keyword:string,keywords?:string[])=>void;requestSuggestions:boolean}){
 const prefs=usePreferences();useEffect(()=>{if(prefs.ready&&Array.isArray(prefs.settings.translateTargets))setLocales((prefs.settings.translateTargets as string[]).map(value=>Object.entries(languages).find(([,item])=>item.translationId===value)?.[0]??value));},[prefs.ready,prefs.settings.translateTargets]);
 const [caps,setCaps]=useState<Record<string,unknown>>({});
 useEffect(()=>{setCaps({});if(!source)return;const abort=new AbortController();void api.source(source,abort.signal).then(value=>{if(!abort.signal.aborted)setCaps((value.manifest?.capabilities??{}) as Record<string,unknown>);}).catch(()=>{});return()=>abort.abort();},[source]);
 const [suggestions,setSuggestions]=useState<Array<{label:string;keyword:string}>>([]),[candidates,setCandidates]=useState<Candidate[]>([]),[locales,setLocales]=useState(['en','ja']),[words,setWords]=useState<string[]>([]),[error,setError]=useState(''),[busy,setBusy]=useState(false);const active=useRef<AbortController|undefined>(undefined);
 useEffect(()=>()=>active.current?.abort(),[]);
 useEffect(()=>{
  active.current?.abort();setBusy(false);setWords([]);setCandidates([]);setError('');setSuggestions([]);
  // 组合框已经请求过联想；仅独立站点表单在用户允许时自行请求。
  if(!requestSuggestions||!source||!keyword.trim()||caps.searchSuggestions!==true)return;
  const abort=new AbortController(),timer=setTimeout(()=>{
   void api.suggestions(keyword,source,abort.signal).then(value=>{
    if(!abort.signal.aborted)setSuggestions(value.items);
   }).catch(()=>{});
  },300);
  return()=>{clearTimeout(timer);abort.abort();};
 },[keyword,source,caps.searchSuggestions,requestSuggestions]);
 const run=async(action:(signal:AbortSignal)=>Promise<void>)=>{active.current?.abort();const abort=new AbortController();active.current=abort;setBusy(true);setError('');try{await action(abort.signal);}catch(reason){if(!abort.signal.aborted)setError(reason instanceof Error?reason.message:String(reason));}finally{if(active.current===abort)setBusy(false);}};
 return <details className="search-tools"><summary>{t('建议、链接解析与多语言搜索')}</summary><div className="tag-row">{suggestions.map(item=><button className="chip" type="button" key={item.keyword} onClick={()=>search(item.keyword)}>{item.label}</button>)}</div><div className="action-row"><button className="chip" type="button" disabled={busy||!keyword.trim()} onClick={()=>void run(async signal=>{const result=await request<{items:Candidate[]}>('/api/v1/search/resolve',{method:'POST',body:JSON.stringify({input:keyword,source:source||undefined}),signal});setCandidates(result.items);if(!result.items.length)setError(t('没有识别到可打开的站点内容。'));})}>{t('识别链接或编号')}</button>{source&&caps.random===true?<button className="chip" type="button" disabled={busy} onClick={()=>void run(async signal=>{const result=await request<{href:string}>('/api/v1/sources/'+encodeURIComponent(source)+'/random',{method:'POST',body:'{}',signal});navigate(result.href);})}>{t('随机作品')}</button>:null}</div><ul>{candidates.map((item,index)=><li key={index}>{item.href?<a href={item.href} onClick={event=>{event.preventDefault();navigate(item.href!);}}>{item.source} · {item.workId??item.type}</a>:item.url?<a href={item.url} target="_blank" rel="noreferrer">{item.source} · {t('打开外部链接')}</a>:null}</li>)}</ul><fieldset><legend>{t('翻译关键词后合并搜索')}</legend><p>{t('仅点击翻译时将关键词发送至Google翻译服务。原始关键词和筛选条件会保留。')}</p>{Object.entries(languages).map(([locale,info])=><label key={locale}><input type="checkbox" checked={locales.includes(locale)} onChange={event=>{const next=event.target.checked?[...locales,locale]:locales.filter(item=>item!==locale);setLocales(next);void prefs.save({translateTargets:next.map(value=>languages[value as keyof typeof languages].translationId)});}}/>{languageNames[locale]??info.name}</label>)}<button className="chip" type="button" disabled={busy||!keyword.trim()||!locales.length} onClick={()=>void run(async signal=>{const result=await request<{translations:Record<string,string>;failed:number}>('/api/v1/search/translate',{method:'POST',body:JSON.stringify({text:keyword,locales,confirmed:true}),signal});setWords([...new Set([keyword,...Object.values(result.translations)])].slice(0,8));if(result.failed)setError(t('部分语言翻译失败，已保留成功结果和原词。'));})}>{t('翻译关键词')}</button>{words.length?<><div className="tag-row">{words.map(word=><button className="chip" type="button" key={word} onClick={()=>search(word)}>{word}</button>)}</div><button className="primary-link" type="button" onClick={()=>search(keyword,words)}>{t('合并搜索这些关键词')}</button></>:null}</fieldset>{busy?<button className="chip" type="button" onClick={()=>{active.current?.abort();setBusy(false);}}>{t('取消')}</button>:null}{error?<p role="alert">{error}</p>:null}</details>;
}
