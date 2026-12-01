'use strict';
const StarPersonalization=(()=>{
 const controls={
  suggestedPrompts:'personalizationSuggestedPrompts',
  webSearch:'personalizationWebSearch',
  librarySearch:'personalizationLibrarySearch'
 };
 const enabled=id=>$(id).checked;
 const normalize=text=>text.normalize('NFKC').toLowerCase();
 const termsToIgnore=new Set('what which when where how why who can could would should does about please help show tell give find look search library file text summarize summary explain review list and the for are with from this that have into want some information 资料 料库 文件 搜索 请问 回答 概括 要点 主要 问题 什么 如何 帮我 分析 总结'.split(' '));
 const isCurrent=(owner,revision)=>owner&&owner===accountEmail&&revision===accountIdentityRevision;
 const maxTextBytes=128*1024;
 let suggestionFiles=null;

 async function listTextFiles(owner,revision){
  const result=await sendWorkspaceRequest({action:'listFiles',view:'all',pageSize:40},owner,revision,true);
  return (result.files||[]).filter(file=>file.trashed===false&&file.mime==='text/plain'&&
   typeof file.name==='string'&&typeof file.id==='string'&&file.size>0&&file.size<=maxTextBytes);
 }
 function setSuggestion(id,topic,label,prompt){
  const button=$(id);
  button.hidden=!topic;
  button.disabled=busy;
  button.querySelector('strong').textContent=topic?label:'';
  button.querySelector('small').textContent=topic||'';
  button.dataset.prompt=topic?prompt:'';
 }
 function renderSuggestions(){
  const on=enabled('suggestedPrompts');
  $('suggestionPrompts').hidden=!on;
  if(!on||$('welcome').hidden)return;
  const title=accountEmail&&cloudReady
   ? chats.find(chat=>chat.messages?.length&&chat.title?.trim()&&chat.title!==t('新的对话'))?.title.trim().slice(0,100)
   : '';
  const usable=accountEmail&&enabled('librarySearch');
  const owner=accountEmail,revision=accountIdentityRevision;
  if(usable&&!(suggestionFiles?.owner===owner&&suggestionFiles.revision===revision)){
   const pending={owner,revision,name:''};
   suggestionFiles=pending;
   listTextFiles(owner,revision).then(files=>{
    if(suggestionFiles!==pending||!isCurrent(owner,revision)||!enabled('librarySearch'))return;
    pending.name=files[0]?.name||'';
    if(!pending.name)return;
    renderSuggestions();
   }).catch(()=>{});
  }
  const name=usable&&suggestionFiles?.owner===owner&&suggestionFiles.revision===revision?suggestionFiles.name:'';
  setSuggestion('suggestedChat',title,t('继续最近的话题'),title&&t('我想继续聊「{0}」。先问我接下来想重点了解什么。',title));
  setSuggestion('suggestedFile',name,t('查看资料库文件'),name&&t('请用资料库中的「{0}」回答，概括它的要点。',name));
  $('ideaPrompt').hidden=Boolean(title);
  $('writingPrompt').hidden=Boolean(name);
 }
 function searchTerms(query){
  const words=new Set();
  for(const match of query.matchAll(/\p{Script=Han}+|[\p{L}\p{N}]+/gu)){
   const part=match[0];
   if(/^\p{Script=Han}/u.test(part)){
    for(let i=0;i<part.length-1&&words.size<18;i++){
     const pair=part.slice(i,i+2);
     if(!termsToIgnore.has(pair))words.add(pair);
    }
   }else if(part.length>=3&&!termsToIgnore.has(part))words.add(part);
   if(words.size>=18)break;
  }
  return [...words];
 }
 async function libraryExcerpts(question,owner,revision,inConversation){
  let expired=false;
  const active=()=>!expired&&isCurrent(owner,revision)&&inConversation()&&enabled('librarySearch');
  if(!active())return [];
  const query=normalize(question.slice(0,1200)),terms=searchTerms(query);
  if(!terms.length)return [];
  let timeout;
  const deadline=new Promise(resolve=>{timeout=setTimeout(()=>{expired=true;resolve([]);},2400);});
  const search=async()=>{
   const files=await listTextFiles(owner,revision);
   const ranked=files.map(file=>{
    const name=normalize(file.name);const stem=name.replace(/\.[a-z0-9]{1,6}$/i,'');
    const named=query.includes(name)||(stem.length>=4&&query.includes(stem));
    return {file,named,score:(named?50:0)+terms.filter(term=>name.includes(term)).length};
   }).sort((left,right)=>right.score-left.score).slice(0,3);
   const excerpts=[];
   for(const {file,named,score} of ranked){
    if(!active())return [];
    if(excerpts.length>=2)break;
    let content;
    try{
     const result=await sendWorkspaceRequest({action:'readFile',id:file.id},owner,revision,true);
     if(!active())return [];
     if(result.mime!=='text/plain'||typeof result.data!=='string'||result.data.length>Math.ceil(maxTextBytes/3)*4)continue;
     content=new TextDecoder('utf-8',{fatal:true}).decode(Uint8Array.from(atob(result.data),char=>char.charCodeAt(0)));
    }catch{continue;}
    if(!content.trim())continue;
    const normalized=normalize(content);
    const matching=terms.filter(term=>normalized.includes(term));
    if(!named&&matching.length<Math.min(2,terms.length)&&!(score&&matching.length))continue;
    const lower=content.toLowerCase();
    const match=matching.map(term=>lower.indexOf(term));
    const position=match.filter(index=>index>=0).sort((a,b)=>a-b)[0]??0;
    const start=named?0:Math.max(0,position-140);
    excerpts.push({file:file.name,excerpt:content.slice(start,start+850).trim()});
   }
   return active()?excerpts:[];
  };
  try{return await Promise.race([search().catch(()=>[]),deadline]);}
  finally{clearTimeout(timeout);}
 }

 for(const [id,preference] of Object.entries(controls)){
  const control=$(id);
  const fallback=id==='webSearch'?StarStore.preference('webSearch',true)!==false:true;
  control.checked=StarStore.preference(preference,fallback)!==false;
  control.addEventListener('change',()=>{
   $('personalizationStatus').textContent=StarStore.write(preference,control.checked)?'':t('无法保存设置，请检查浏览器存储空间。');
   if(id==='librarySearch')suggestionFiles=null;
   renderSuggestions();
  });
 }
 document.addEventListener('murmwick:personalization-opening',refreshSearchControls);
 document.addEventListener('murmwick:languagechanged',renderSuggestions);
 document.addEventListener('murmwick:ready',renderSuggestions);
 $('libraryDialog').addEventListener('close',()=>{suggestionFiles=null;renderSuggestions();});
 document.addEventListener('murmwick:account-changed',()=>{
  suggestionFiles=null;
  setSuggestion('suggestedChat','','','');setSuggestion('suggestedFile','','','');
  $('ideaPrompt').hidden=false;$('writingPrompt').hidden=false;
 });
 return {renderSuggestions,libraryExcerpts};
})();
