import { uuid } from './uuid.js';
import { useEffect, useRef, useState } from 'react';
import { request } from './api.js';
import { t } from './i18n.js';

type SavedNote = {note:string; version:number};
export function NovelNoteEditor({path, note, disabled, onSaved, reload}: {
  path:string; note:{id:string; note?:string; version:number}; disabled:boolean;
  onSaved:(value:SavedNote)=>void; reload:(signal:AbortSignal)=>Promise<void>;
}) {
  const [draft,setDraft]=useState<SavedNote>();
  const [error,setError]=useState('');
  const [saving,setSaving]=useState(false);
  const scope=useRef<AbortController | undefined>(undefined);
  useEffect(()=>{const controller=new AbortController();scope.current=controller;return ()=>controller.abort();},[]);
  const save=async()=>{
    const signal=scope.current?.signal;
    if(!draft || saving || disabled || !signal || signal.aborted) return;
    setError(''); setSaving(true);
    try {
      const value=await request<SavedNote>(path+'/'+encodeURIComponent(note.id),{
        method:'PATCH', body:JSON.stringify({...draft,requestKey:uuid()}),
      });
      if(!signal.aborted){onSaved(value); setDraft(undefined);}
    } catch(reason) {
      if(signal.aborted)return;
      setError(t('保存失败：')+String((reason as Error).message));
      await reload(signal).catch(()=>{});
    } finally {if(!signal.aborted)setSaving(false);}
  };
  if(!draft) return <button className="chip" disabled={disabled} onClick={()=>{setDraft({note:note.note??'',version:note.version});setError('');}}>{t('编辑')}</button>;
  return <div>
    <textarea aria-label={t('标注备注')} value={draft.note} maxLength={4000} disabled={saving} onChange={e=>setDraft({...draft,note:e.target.value})}/>
    {error && <p role="alert">{error}</p>}
    <button className="chip" disabled={saving || disabled || draft.version!==note.version} onClick={()=>void save()}>{t('保存')}</button>
    <button className="chip" disabled={saving} onClick={()=>{setDraft(undefined);setError('');}}>{t('取消')}</button>
  </div>;
}
