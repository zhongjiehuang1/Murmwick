'use strict';
// The model supplies bounded data only. It never supplies executable code or markup.
(function(root){
const MAX_VISUALS=6;
const visualKeys=new WeakMap();
const conversationInstruction=`Answer the latest request in context, using the user's language and leading with the answer. Follow the most recent relevant topic and corrections when the user follows up. Honor explicit requests for length and format. For explanations, plans, and comparisons, cover every part of the request. Give the reasoning in short sections, work through a concrete example, and include relevant assumptions or trade-offs. For a multi-stage mechanism, show what goes in, what changes at each stage, and what comes out. Use a flow for the stages and a working slider when changing an input helps explain the mechanism. Describe what to change and what result to look for. Use a Markdown table with meaningful columns for a comparison when it helps. Keep greetings and simple factual answers direct. Omit visuals for strict output formats or when they add no information.`;
const visualizationWorkflowInstruction=`The user is asking how visualization works in this chat. Explain the actual division of work: the model emits labeled data and the Murmwick browser validates and renders it. Walk through intent, structured description, validation and rendering. Give an inline flow diagram using kind flow and a separate working slider demo with clearly illustrative values, explaining how the output changes without another model request. Compare when to choose a flow, a static comparison chart, or a slider demo in a short Markdown table. Keep the example relevant to the explanation and do not imply the demo runs a real decision model.`;
const instruction=`Use labeled diagrams when parts, paths, mechanisms, or spatial relationships are easier to understand visually. Put each visual beside the relevant explanation. Use arrows, labels and contrasting colors to explain relationships. Check that positions, directions, signs and values agree with the explanation. Keep labels in the canvas. Use motion only to show meaningful change. Use the answer language. Output geometry in fenced star-visual JSON blocks. Use only this schema: {"version":1,"title":"short title","description":"what the animation represents","duration":6,"objects":[...]} in a 640 by 320 coordinate space. Allowed objects: {"type":"wave","label":"E","y":100,"amplitude":35,"cycles":2,"speed":1,"color":"#7258c7"}; {"type":"arrow","x":100,"y":150,"x2":180,"y2":150,"color":"#7258c7","label":"field"}; {"type":"line","x":100,"y":150,"x2":180,"y2":150,"color":"#7258c7"}; {"type":"circle","x":80,"y":120,"r":20,"color":"#7258c7","label":"charge"}; {"type":"rect","x":70,"y":100,"width":80,"height":40,"color":"#7258c7","label":"magnet"}; {"type":"text","x":100,"y":70,"text":"label","color":"#52436d"}. Objects except wave may optionally have "motion":{"dx":60,"dy":0,"phase":0} to oscillate sinusoidally. Wave speed is cycles per animation period; dx/dy are maximum displacements in pixels; phase is radians. At most 24 objects. Use valid JSON and hex colors. Never use this format in JSON-only output.`;
const explanationInstruction=`Place each fenced star-explain JSON block beside the paragraph it explains. For a flow diagram use {"version":1,"kind":"flow","title":"Title","items":[{"label":"Stage","detail":"What happens at this stage"}]} with 2–8 ordered stages. Use kind steps for expandable explanations. For comparable nonnegative quantities use kind bars, and for a sequence of changes across ordered points use kind line. Both use 2–8 items {"label":"Point","value":12,"detail":"optional context"} and an optional unit. A line chart displays points at equal distances and accepts negative values. For an interactive demo use {"version":1,"kind":"simulation","title":"Title","description":"Explain assumptions and clearly mark illustrative numbers","outputLabel":"Result","unit":"%","base":0,"inputs":[{"label":"Factor","min":0,"max":100,"value":30,"step":1,"weight":0.6}],"thresholds":[{"minimum":50,"label":"Example outcome"}]}. The browser renders sliders and computes base + sum(input × weight). Include 1–4 inputs; optional thresholds must be sorted from low to high. Use this only when that formula accurately illustrates the example. Show up to ${MAX_VISUALS} complementary visuals per reply when each explains a distinct point. Use the user's language, label illustrative values, and never invent measurements. Omit visuals for structured-output requests.`;
function visualizationWorkflowLanguage(question){
 if(typeof question!=='string')return '';
 const text=question.normalize('NFKC').trim();
 if(/^(?:请问\s*)?(?:你们?是?(?:如何|怎么|怎样)(?:做到|实现|做出|做)(?:(?:这种|这样的)可视化|可视化)的?|(?:你们?的|Murmwick\s*的?\s*|这种|这里的)可视化是?(?:如何|怎么|怎样)(?:实现|做到|做出|做)的?)[。！？.!?]*$/iu.test(text))return 'zh';
 if(/^how (?:do|did|does|can) (?:you|murmwick|this chat) (?:do|make|create|build|implement|render|generate) (?:(?:these|those|the|your|interactive) )?visuali[sz]ations?(?: (?:here|in (?:this )?chat))?[.!?]*$/i.test(text))return 'en';
 return '';
}
function validateExplanation(raw){
 if(typeof raw!=='string'||raw.length>8000)return null;
 let spec;try{spec=JSON.parse(raw);}catch{return null;}
 const label=(value,max)=>typeof value==='string'&&value.trim().length>0&&value.length<=max;
 if(spec?.version===1&&spec.kind==='simulation'){
  const bounded=(value,max)=>Number.isFinite(value)&&Math.abs(value)<=max;
  if(!label(spec.title,120)||!label(spec.description,480)||!label(spec.outputLabel,80)||
    (spec.unit!==undefined&&!label(spec.unit,32))||!bounded(spec.base,1e6)||
    !Array.isArray(spec.inputs)||spec.inputs.length<1||spec.inputs.length>4)return null;
  if(!spec.inputs.every(item=>item&&label(item.label,80)&&bounded(item.min,1e6)&&bounded(item.max,1e6)&&item.min<item.max&&
    bounded(item.value,1e6)&&item.value>=item.min&&item.value<=item.max&&bounded(item.step,1e6)&&
    item.step>0&&item.step<=item.max-item.min&&bounded(item.weight,1000)))return null;
  if(spec.thresholds!==undefined&&(!Array.isArray(spec.thresholds)||spec.thresholds.length>6||
    !spec.thresholds.every((item,i)=>item&&bounded(item.minimum,5e9)&&label(item.label,100)&&
    (i===0||item.minimum>spec.thresholds[i-1].minimum))))return null;
  return spec;
 }
 if(!spec||spec.version!==1||!['flow','steps','bars','line'].includes(spec.kind)||!label(spec.title,120)||
    !Array.isArray(spec.items)||spec.items.length<2||spec.items.length>8)return null;
 if(spec.unit!==undefined&&!label(spec.unit,32))return null;
 const quantitative=spec.kind==='bars'||spec.kind==='line';
 for(const item of spec.items){
  if(!item||!label(item.label,80))return null;
  if((!quantitative||item.detail!==undefined)&&!label(item.detail,400))return null;
  if(spec.kind==='bars'&&(!Number.isFinite(item.value)||item.value<0))return null;
  if(spec.kind==='line'&&(!Number.isFinite(item.value)||Math.abs(item.value)>1e12))return null;
 }
 return spec;
}
function makeLineChart(spec){
 const unit=spec.unit?' '+spec.unit:'';
 const number=new Intl.NumberFormat(undefined,{maximumSignificantDigits:10});
 const tick=new Intl.NumberFormat(undefined,{notation:'compact',maximumSignificantDigits:3});
 const chart=svg('svg',{viewBox:'0 0 480 200',role:'img','aria-label':spec.title+unit});
 chart.classList.add('star-line-chart');
 const left=54,right=432,top=25,bottom=166;
 const values=spec.items.map(item=>item.value);
 const min=Math.min(...values),max=Math.max(...values);
 const margin=min===max?Math.max(1,Math.abs(min)*0.05):(max-min)*0.06;
 const low=min-margin,high=max+margin;
 const points=values.map((value,index)=>[left+(right-left)*index/(values.length-1),bottom-(bottom-top)*(value-low)/(high-low)]);
 if(spec.unit){
  const axisUnit=svg('text',{x:left,y:15});
  axisUnit.textContent=spec.unit;
  chart.append(axisUnit);
 }
 for(const fraction of [0,0.25,0.5,0.75,1]){
  const y=bottom-(bottom-top)*fraction;
  const value=low+(high-low)*fraction;
  chart.append(svg('line',{x1:left,y1:y,x2:right,y2:y,class:'star-line-grid'}));
  const label=svg('text',{x:left-7,y:y+4,'text-anchor':'end'});
  label.textContent=tick.format(Math.abs(value)<(high-low)*1e-9?0:value);
  chart.append(label);
 }
 chart.append(svg('polyline',{points:points.map(point=>point.join(',')).join(' '),class:'star-line-series'}));
 const data=document.createElement('details'),summary=document.createElement('summary'),list=document.createElement('ul');
 summary.textContent=root.t?root.t('图表数据'):'Chart data';
 data.append(summary,list);
 spec.items.forEach((item,index)=>{
  const [x,y]=points[index];
  const dot=svg('circle',{cx:x,cy:y,r:4,class:'star-line-point'});
  const title=svg('title',{});
  title.textContent=item.label+' · '+number.format(item.value)+unit;
  dot.append(title);
  chart.append(dot);
  if(index===0||index===points.length-1||points.length>=4&&index===Math.floor(points.length/2)){
   const label=svg('text',{x,y:bottom+22,'text-anchor':index===0?'start':index===points.length-1?'end':'middle'});
   const characters=[...item.label];
   label.textContent=characters.length>9?characters.slice(0,8).join('')+'…':item.label;
   chart.append(label);
  }
  const entry=document.createElement('li');
  entry.textContent=title.textContent+(item.detail?' · '+item.detail:'');
  list.append(entry);
 });
 return [chart,data];
}
function makeExplanation(spec){
 const el=(tag,cls,value)=>{const node=document.createElement(tag);node.className=cls;if(value!==undefined)node.textContent=value;return node;};
 const panel=el('section','star-visual star-explanation');
 panel.append(el('strong','star-visual-header',spec.title));
 if(spec.kind==='simulation'){
  panel.append(el('p','star-visual-description',spec.description));
  const controls=el('div','star-simulation-controls');
  const format=new Intl.NumberFormat(undefined,{maximumFractionDigits:3});
  const sliders=spec.inputs.map(item=>{
   const label=el('label','star-simulation-input'),caption=el('span','star-explanation-value');
   const value=el('span',''),slider=el('input','');
   caption.append(el('strong','',item.label),value);
   slider.type='range';slider.min=String(item.min);slider.max=String(item.max);
   slider.step=String(item.step);slider.value=String(item.value);slider.setAttribute('aria-label',item.label);
   label.append(caption,slider);controls.append(label);
   return {item,slider,value};
  });
  const result=el('output','star-simulation-result'),reset=el('button','',root.t?root.t('重置参数'):'Reset inputs');
  reset.type='button';result.setAttribute('aria-live','polite');
  const render=()=>{
   let total=spec.base;
   for(const {item,slider,value} of sliders){total+=Number(slider.value)*item.weight;value.textContent=format.format(Number(slider.value));}
   const threshold=spec.thresholds?.findLast(item=>total>=item.minimum);
   result.textContent=spec.outputLabel+' · '+format.format(total)+(spec.unit?' '+spec.unit:'')+(threshold?' · '+threshold.label:'');
  };
  for(const {slider} of sliders)slider.addEventListener('input',render);
  reset.onclick=()=>{for(const {item,slider} of sliders)slider.value=String(item.value);render();};
  panel.append(controls,result,reset);render();
 }else if(spec.kind==='line'){
  panel.append(...makeLineChart(spec));
 }else if(spec.kind==='flow'){
  const list=el('ol','star-explanation-flow');
  for(const item of spec.items){
   const row=el('li','');
   row.append(el('strong','',item.label),el('p','',item.detail));
   list.append(row);
  }
  panel.append(list);
 }else if(spec.kind==='steps'){
  const list=el('ol','star-explanation-steps');
  spec.items.forEach((item,index)=>{
   const row=el('li','');
   const step=el('details','');step.open=index===0;
   step.append(el('summary','',item.label),el('p','',item.detail));
   row.append(step);list.append(row);
  });
  panel.append(list);
 }else{
  const list=el('ul','star-explanation-bars');
  const max=Math.max(...spec.items.map(item=>item.value));
  const format=new Intl.NumberFormat(undefined,{maximumSignificantDigits:12});
  for(const item of spec.items){
   const row=el('li',''), meter=el('progress','');
   meter.max=max||1;meter.value=item.value;meter.setAttribute('aria-hidden','true');
   const heading=el('div','star-explanation-value');
   heading.append(el('span','',item.label),el('span','',format.format(item.value)+(spec.unit?' '+spec.unit:'')));
   row.append(heading,meter);
   if(item.detail)row.append(el('small','',item.detail));
   list.append(row);
  }
  panel.append(list);
 }
 return panel;
}
const voiceStopWords=new Set([
 'about','also','and','are','been','being','can','could','from','have','here','into','just','like','more',
 'only','over','same','some','that','the','their','them','then','there','these','they','this','those','through',
 'together','under','used','using','very','want','was','were','what','when','where','which','will','with','would','you','your',
 'chart','compare','comparison','let','diagram','explanation','figure','label','part','see','show','step','visual',
 '下面','两种','我们','来看','图中','可以','这个','这种','就是','的是','一个','一些','一下','这里','这样','然后','所以','因此','如何','什么','部分','示意','对比','步骤'
]);
function voiceTerms(text){
 const terms=new Set();
 for(const match of text.normalize('NFKC').toLowerCase().matchAll(/\p{Script=Han}+|(?:(?!\p{Script=Han})[\p{L}\p{N}])+/gu)){
  const word=match[0];
  if(/\p{Script=Han}/u.test(word)){
   const characters=[...word];
   for(let i=1;i<characters.length;i++){
    const term=characters[i-1]+characters[i];
    if(!voiceStopWords.has(term))terms.add(term);
   }
  }else{
   const term=word.replace(/(?<=[a-z]{3})s$/,'');
   if((term.length>=3||/^\d+$/.test(term))&&!voiceStopWords.has(term))terms.add(term);
  }
 }
 return terms;
}
function voiceVisual(raw){
 const scene=validate(raw),spec=scene||validateExplanation(raw);
 if(!spec)return null;
 const fence=scene?'star-visual':'star-explain';
 const cue=typeof spec.cue==='string'?spec.cue.slice(0,80):'';
 const items=spec.items||spec.inputs||[];
 const names=scene?spec.objects.map(part=>part.label):items.flatMap(item=>[item.label,String(item.value??'')]);
 const descriptions=scene?[spec.description,...spec.objects.map(part=>part.text)]:[spec.description,...items.map(item=>item.detail)];
 const terms=new Map();
 for(const [texts,weight] of [[[spec.title,cue],4],[names,2],[descriptions,1]]){
  for(const term of voiceTerms(texts.filter(text=>typeof text==='string').join(' '))){
   if(!terms.has(term))terms.set(term,weight);
  }
 }
 return {title:spec.title,cue,terms,block:'```'+fence+'\n'+JSON.stringify(spec)+'\n```'};
}
function voiceSections(transcript){
 const sections=[];
 let start=0;
 function record(end){
  const text=transcript.slice(start,end);
  if(text.trim())sections.push({end,terms:voiceTerms(text)});
  start=end;
 }
 for(const match of transcript.matchAll(/(?:[。！？!?；;]+|[.]+(?=\s|$))["'”’）)」』]*|\n+/g))record(match.index+match[0].length);
 if(start<transcript.length)record(transcript.length);
 return sections;
}
function voicePlacements(transcript,visuals,sections){
 const placements=Array(visuals.length).fill(-1);
 const used=new Set();
 const normalized=transcript.toLowerCase();
 const substantive=sections.map((section,index)=>section.terms.size>=4?index:-1).filter(index=>index>=0);
 const candidates=substantive.length?substantive:sections.map((_,index)=>index);
 const frequencies=new Map();
 for(const section of sections){
  for(const term of section.terms)frequencies.set(term,(frequencies.get(term)||0)+1);
 }
 for(const [index,visual] of visuals.entries()){
  const cue=visual.cue.trim().toLowerCase();
  if(!cue)continue;
  const start=normalized.indexOf(cue);
  if(start<0)continue;
  const section=sections.findIndex(({end})=>end>=start+cue.length);
  if(section>=0){placements[index]=section;used.add(section);}
 }
 const matches=[];
 for(const [index,visual] of visuals.entries()){
  if(placements[index]>=0)continue;
  const options=[];
  for(const [section,entry] of sections.entries()){
   let score=0;
   for(const term of entry.terms){
    score+=(visual.terms.get(term)||0)/(1+0.4*(frequencies.get(term)-1));
   }
   if(entry.terms.size<4)score*=0.8;
   if(score>=3)options.push({section,score});
  }
  options.sort((a,b)=>b.score-a.score);
  if(options.length)matches.push({index,options});
 }
 matches.sort((a,b)=>b.options[0].score-a.options[0].score);
 for(const {index,options} of matches){
  const best=options[0];
  const choice=options.find(option=>!used.has(option.section)&&option.score>=best.score*0.7)||best;
  placements[index]=choice.section;
  used.add(choice.section);
 }
 // If a turn has no meaningful lexical overlap, spread the remaining figures
 // over substantive speech in their original order using any matched neighbors.
 for(const [index,section] of placements.entries()){
  if(section>=0)continue;
  const before=placements.slice(0,index).findLast(value=>value>=0)??-1;
  const after=placements.slice(index+1).find(value=>value>=0)??sections.length;
  const inOrder=candidates.filter(value=>value>before&&value<after&&!used.has(value));
  const unused=candidates.filter(value=>!used.has(value));
  const choices=inOrder.length?inOrder:unused.length?unused:candidates;
  const target=candidates[Math.floor((index+0.5)*candidates.length/visuals.length)];
  const nearest=choices.reduce((best,value)=>Math.abs(value-target)<Math.abs(best-target)?value:best);
  placements[index]=nearest;
  used.add(nearest);
 }
 return placements;
}
function placeVoiceVisuals(transcript,visuals){
 const sections=voiceSections(transcript);
 if(!sections.length)return visuals.map(visual=>visual.block).join('\n\n');
 const placements=voicePlacements(transcript,visuals,sections);
 const slots=new Map();
 for(const [index,visual] of visuals.entries()){
  const end=sections[placements[index]].end;
  if(!slots.has(end))slots.set(end,[]);
  slots.get(end).push(visual.block);
 }
 const parts=[];
 let previous=0;
 for(const [end,blocks] of [...slots].sort(([a],[b])=>a-b)){
  parts.push(transcript.slice(previous,end).trim(),...blocks);
  previous=end;
 }
 parts.push(transcript.slice(previous).trim());
 return parts.filter(Boolean).join('\n\n');
}
function addToVoiceReply(message,visual){
 if(!message.voiceVisuals){
  message.voiceVisuals=[];
  message.voiceTranscript=message.content;
 }
 if(message.voiceVisuals.length>=MAX_VISUALS||message.voiceVisuals.some(item=>item.block===visual.block))return;
 message.voiceVisuals.push(visual);
 message.content=placeVoiceVisuals(message.voiceTranscript,message.voiceVisuals);
}
function appendVoiceTranscript(message,text){
 if(!message.voiceVisuals){message.content+=text;return;}
 message.voiceTranscript+=text;
 message.content=placeVoiceVisuals(message.voiceTranscript,message.voiceVisuals);
}
const svgNS='http://www.w3.org/2000/svg',colors=['#6f59c7','#168b97','#dc8957','#598777','#be6080'];
function svg(name,attrs){
 const node=document.createElementNS(svgNS,name);
 for(const [key,value] of Object.entries(attrs))node.setAttribute(key,String(value));
 return node;
}
function validate(raw){
 if(typeof raw!=='string'||raw.length>32000)return null;let v;try{v=JSON.parse(raw);}catch{return null;}
 const num=(x,min,max)=>typeof x==='number'&&Number.isFinite(x)&&x>=min&&x<=max;
 const str=(x,max)=>typeof x==='string'&&x.length<=max;
 if(!v||Array.isArray(v)||v.version!==1||!str(v.title,120)||!str(v.description,500)||!num(v.duration,1,30)||!Array.isArray(v.objects)||v.objects.length<1||v.objects.length>24)return null;
 for(const o of v.objects){
  if(!o||Array.isArray(o)||!['wave','line','arrow','circle','rect','text'].includes(o.type))return null;
  if(o.color!==undefined&&(typeof o.color!=='string'||!/^#[0-9a-f]{6}$/i.test(o.color)))return null;
  if(o.label!==undefined&&!str(o.label,100))return null;
  if(o.motion!==undefined&&(!o.motion||Array.isArray(o.motion)||!['dx','dy','phase'].every(k=>o.motion[k]===undefined||num(o.motion[k],-640,640))))return null;
  const fields=o.type==='wave'?['y','amplitude','cycles','speed']:o.type==='circle'?['x','y','r']:o.type==='rect'?['x','y','width','height']:o.type==='text'?['x','y']:['x','y','x2','y2'];
  if(!fields.every(k=>num(o[k],-1024,1024)))return null;
  if(o.type==='wave'&&(!num(o.amplitude,0,160)||!num(o.cycles,0.1,10)||!num(o.speed,-5,5)))return null;
  if(o.type==='circle'&&!num(o.r,1,150))return null;
  if(o.type==='rect'&&(!num(o.width,1,640)||!num(o.height,1,320)))return null;
  if(o.type==='text'&&!str(o.text,120))return null;
 }
 return v;
}
function make(spec){
 const el=(name,cls,text)=>{const n=document.createElement(name);if(cls)n.className=cls;if(text!==undefined)n.textContent=text;return n;};
 const panel=el('section','star-visual'),header=el('div','star-visual-header'),title=el('strong','',spec.title),description=el('p','star-visual-description',spec.description);
 const stage=svg('svg',{viewBox:'0 0 640 320',role:'img','aria-label':spec.title+': '+spec.description});stage.classList.add('star-visual-stage');
 const controls=el('div','star-visual-controls'),toggle=el('button','',root.t?root.t('暂停动画'):'Pause'),label=el('label','',root.t?root.t('速度'):'Speed'),slider=el('input');toggle.type='button';slider.type='range';slider.min='0.25';slider.max='2';slider.step='0.25';slider.value='1';label.append(slider);controls.append(toggle,label);header.append(title);panel.append(header,description,stage,controls);
 const animated=spec.objects.some(o=>o.type==='wave'?o.speed!==0:o.motion&&(o.motion.dx||o.motion.dy));
 if(!animated)controls.remove();
 const reduced=typeof matchMedia==='function'&&matchMedia('(prefers-reduced-motion: reduce)').matches;let running=animated&&!reduced,last=0,time=0,frame=0;toggle.textContent=running?(root.t?root.t('暂停动画'):'Pause'):(root.t?root.t('播放动画'):'Play');
 const shapes=spec.objects.map((o,i)=>{const color=o.color||colors[i%colors.length],group=svg('g',{});stage.append(group);let shape;
  if(o.type==='wave'){shape=svg('path',{fill:'none',stroke:color,'stroke-width':4,'stroke-linecap':'round'});group.append(shape);}
  else if(o.type==='line'||o.type==='arrow'){shape=svg('line',{x1:o.x,y1:o.y,x2:o.x2,y2:o.y2,stroke:color,'stroke-width':4,'stroke-linecap':'round'});group.append(shape);if(o.type==='arrow'){const a=Math.atan2(o.y2-o.y,o.x2-o.x),size=12,points=[[o.x2,o.y2],[o.x2-size*Math.cos(a-0.5),o.y2-size*Math.sin(a-0.5)],[o.x2-size*Math.cos(a+0.5),o.y2-size*Math.sin(a+0.5)]];group.append(svg('polygon',{points:points.map(p=>p.join(',')).join(' '),fill:color}));}}
  else if(o.type==='circle'){shape=svg('circle',{cx:o.x,cy:o.y,r:o.r,fill:color,'fill-opacity':0.18,stroke:color,'stroke-width':3});group.append(shape);}
  else if(o.type==='rect'){shape=svg('rect',{x:o.x,y:o.y,width:o.width,height:o.height,rx:8,fill:color,'fill-opacity':0.2,stroke:color,'stroke-width':3});group.append(shape);}
  else{shape=svg('text',{x:o.x,y:o.y,fill:color,'font-size':18});shape.textContent=o.text;group.append(shape);}
  if(o.label){const x=o.type==='wave'?20:o.type==='rect'?o.x:o.x,y=o.type==='wave'?o.y-45:o.type==='rect'?o.y-9:o.y-12;const txt=svg('text',{x,y,fill:color,'font-size':15,'font-weight':600});txt.textContent=o.label;group.append(txt);}
  return {o,shape,group};
 });
 function draw(){for(const {o,shape,group} of shapes){const phase=time*2*Math.PI/spec.duration;if(o.motion){const f=Math.sin(phase+(o.motion.phase||0));group.setAttribute('transform',`translate(${(o.motion.dx||0)*f} ${(o.motion.dy||0)*f})`);}if(o.type==='wave'){let d='';for(let x=20;x<=620;x+=5){const y=o.y-o.amplitude*Math.sin((x-20)/600*2*Math.PI*o.cycles-phase*o.speed);d+=(x===20?'M':'L')+x+' '+y.toFixed(2)+' ';}shape.setAttribute('d',d);}}}
 function tick(now){frame=0;if(!panel.isConnected)return;if(running){if(last)time+=Math.min(0.1,(now-last)/1000)*Number(slider.value);last=now;draw();frame=requestAnimationFrame(tick);}}
 toggle.onclick=()=>{running=!running;last=0;toggle.textContent=running?(root.t?root.t('暂停动画'):'Pause'):(root.t?root.t('播放动画'):'Play');if(running&&!frame)frame=requestAnimationFrame(tick);};draw();if(running)frame=requestAnimationFrame(tick);return panel;
}
function addVisualizationExamples(element,language,kinds){
 const zh=language==='zh';
 const label=(cn,en)=>zh?cn:en;
 const section=document.createElement('section');
 section.className='star-visual-examples';
 if(!kinds.has('flow')){
  const items=[
   [label('理解问题','Understand the question'),label('从用户的问题里找出要表达的步骤、数量或变量。','Identify the stages, quantities, or variables the user wants to understand.')],
   [label('生成结构化描述','Describe the visual as data'),label('模型生成带标签的数据，例如流程节点、数值和滑块范围。','The model returns labeled data such as stages, values, and slider ranges.')],
   [label('校验数据','Validate the data'),label('Murmwick 检查格式、数量和取值范围，再把可用数据交给组件。','Murmwick checks the format, item counts, and numeric ranges before passing the data to a component.')],
   [label('浏览器渲染','Render in the browser'),label('网页画出流程和图表。拖动滑块后，浏览器用同一套规则即时重算。','The page draws the visual and recalculates its result locally when a slider moves.')]
  ].map(([label,detail])=>({label,detail}));
  section.append(makeExplanation({kind:'flow',title:label('从问题到可视化','From question to visualization'),items}));
 }
 if(!kinds.has('simulation')){
  section.append(makeExplanation({kind:'simulation',title:label('动手试试：调整决策评分','Try it: adjust a decision score'),
   description:label('拖动风险和置信度，观察评分与建议何时变化。评分 = 40 + 0.6 × 置信度 − 0.4 × 风险。数值和阈值仅为演示，计算在浏览器里完成。','Drag risk and confidence to see when the score and suggestion change. Score = 40 + 0.6 × confidence − 0.4 × risk. The values and thresholds are illustrative. The browser does the calculation.'),
   outputLabel:label('示例评分','Example score'),unit:'%',base:40,
   inputs:[{label:label('风险','Risk'),min:0,max:100,value:30,step:1,weight:-0.4},
    {label:label('置信度','Confidence'),min:0,max:100,value:65,step:1,weight:0.6}],
   thresholds:[{minimum:0,label:label('继续收集证据','Gather more evidence')},{minimum:70,label:label('进入下一步评估','Proceed to the next review')}]}));
 }
 if(!element.querySelector('table')){
  const table=document.createElement('table'),caption=document.createElement('caption');
  caption.textContent=label('什么时候用哪种形式','When to use each format');
  table.append(caption);
  const headers=[label('形式','Format'),label('适合回答的问题','Question it helps answer')];
  const rows=[
   [label('流程图','Flow diagram'),label('有哪些步骤，按什么顺序发生？','What happens at each stage and in what order?')],
   [label('静态对比图','Static comparison chart'),label('哪一项更大，相差多少？','Which value is larger, and by how much?')],
   [label('滑块演示','Slider demo'),label('改变一个条件，结果会怎么变？','How does the result change when an input changes?')]
  ];
  const head=document.createElement('thead'),body=document.createElement('tbody');
  const headingRow=document.createElement('tr');
  for(const title of headers){const cell=document.createElement('th');cell.scope='col';cell.textContent=title;headingRow.append(cell);}
  head.append(headingRow);
  for(const values of rows){
   const row=document.createElement('tr');
   for(const value of values){const cell=document.createElement('td');cell.textContent=value;row.append(cell);}
   body.append(row);
  }
  table.append(head,body);section.append(table);
 }
 if(section.childElementCount){
  const heading=document.createElement('h3');heading.textContent=label('Murmwick 可视化说明','Murmwick visualization guide');
  section.prepend(heading);element.append(section);
 }
}
function enhance(element,ready=true,workflowLanguage='',reuse){
 let count=0;
 const kinds=new Set();
 for(const code of element.querySelectorAll('pre > code.language-star-visual, pre > code.language-star-explain')){
  const animation=code.classList.contains('language-star-visual');
  const spec=ready&&(animation?validate:validateExplanation)(code.textContent);
  if(spec&&count++<MAX_VISUALS){
   if(!animation)kinds.add(spec.kind);
   const key=(animation?'diagram:':'explain:')+JSON.stringify(spec);
   const marker=reuse?.(key,code.parentElement);
   const panel=marker??(animation?make(spec):makeExplanation(spec));
   if(!marker)visualKeys.set(panel,key);
   code.parentElement.replaceWith(panel);
  }
  else code.parentElement.remove();
 }
 if(ready&&workflowLanguage)addVisualizationExamples(element,workflowLanguage,kinds);
}
function renderReply(element,write,ready,workflowLanguage){
 const cards=new Map();
 for(const child of element.children){
  const key=visualKeys.get(child);
  if(key===undefined)continue;
  if(!cards.has(key))cards.set(key,[]);
  cards.get(key).push(child);
 }
 if(!cards.size){
  write(element);
  enhance(element,ready,workflowLanguage);
  return;
 }
 const draft=element.ownerDocument.createElement(element.localName);
 const kept=new Map();
 write(draft);
 enhance(draft,ready,workflowLanguage,(key,block)=>{
  if(block.parentElement!==draft)return null;
  const card=cards.get(key)?.shift();
  if(!card)return null;
  const marker=element.ownerDocument.createComment('');
  kept.set(marker,card);
  return marker;
 });
 const next=Array.from(draft.childNodes,child=>kept.get(child)??child);
 const retained=new Set(next);
 const focus=element.ownerDocument.activeElement;
 for(const child of Array.from(element.childNodes)){
  if(!retained.has(child))child.remove();
 }
 // Keep unchanged cards in the document while replacing the text around them.
 let anchor=null;
 for(let i=next.length-1;i>=0;i--){
  const child=next[i];
  if(child.parentNode!==element||child.nextSibling!==anchor)element.insertBefore(child,anchor);
  anchor=child;
 }
 if(focus&&focus!==element.ownerDocument.activeElement&&element.contains(focus))focus.focus({preventScroll:true});
}
const api={maxVisuals:MAX_VISUALS,conversationInstruction,instruction,explanationInstruction,visualizationWorkflowInstruction,visualizationWorkflowLanguage,voiceVisual,placeVoiceVisuals,addToVoiceReply,appendVoiceTranscript,validate,validateExplanation,enhance,renderReply};root.StarVisuals=api;if(typeof module==='object'&&module.exports)module.exports=api;
})(globalThis);
