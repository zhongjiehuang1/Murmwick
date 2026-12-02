const {test}=require('node:test'),assert=require('node:assert/strict'),fs=require('node:fs'),path=require('node:path'),vm=require('node:vm');
const root=path.join(__dirname,'../../main/webapp');
const visuals=require(path.join(root,'visuals.js'));
const scene={version:1,title:'Wave',description:'An oscillating field',duration:6,objects:[{type:'wave',y:120,amplitude:40,cycles:2,speed:1,color:'#7258c7'},{type:'arrow',x:100,y:90,x2:130,y2:90,motion:{dx:10,dy:0,phase:0}}]};
test('visual data is bounded and rejects markup, executable code and invalid geometry',()=>{
 assert.deepEqual(visuals.validate(JSON.stringify(scene)),scene);
 assert.equal(visuals.validate('{"version":1,"objects":[]'),null);
 assert.equal(visuals.validate(JSON.stringify({...scene,objects:[{type:'script',code:'alert(1)'}]})),null);
 assert.equal(visuals.validate(JSON.stringify({...scene,objects:[{...scene.objects[0],color:'url(https://example.test)'}]})),null);
 assert.equal(visuals.validate(JSON.stringify({...scene,objects:Array(25).fill(scene.objects[0])})),null);
 assert.equal(visuals.validate(JSON.stringify({...scene,objects:[{...scene.objects[0],amplitude:1e30}]})),null);
});
function section(source,start,end){const a=source.indexOf(start),b=source.indexOf(end,a);assert(a>=0&&b>a);return source.slice(a,b);}
test('realtime events display user transcription and stream assistant text without manual sending',()=>{
 const source=fs.readFileSync(path.join(root,'advanced.js'),'utf8');const messages=[],statuses=[];let renders=0,stops=0;
 const ctx=vm.createContext({rt:{transcription:false,ignoredResponses:new Set(),transcripts:new Map(),liveTurns:[],responding:true,currentResponse:'old',playing:new Set(),audio:{currentTime:0}},t:x=>x,
  realtimeState:x=>statuses.push(x),realtimeNotice(){},realtimeUi(){},endRealtime(){},stopPlayback(){stops++},queueRender(){renders++},playAudio(){},
  addRtMessage:(role,content)=>{const m={role,content};messages.push(m);return m;}});
 vm.runInContext(section(source,'function finishRealtimeMapReply(state){','function interruptRealtime(){'),ctx);
 vm.runInContext(section(source,'function rtEvent(event){',"$('connectRealtime').onclick"),ctx);
 vm.runInContext("rtEvent({type:'input_audio_buffer.speech_started',item_id:'u1'})",ctx);assert.equal(stops,1);
 vm.runInContext("rtEvent({type:'conversation.item.input_audio_transcription.delta',item_id:'u1',delta:'hello '});rtEvent({type:'conversation.item.input_audio_transcription.delta',item_id:'u1',delta:'world'});rtEvent({type:'conversation.item.input_audio_transcription.completed',item_id:'u1',transcript:'hello world'});",ctx);
 vm.runInContext("rtEvent({type:'response.created',response:{id:'new'}});rtEvent({type:'response.output_audio_transcript.delta',response_id:'new',delta:'Hi there'});",ctx);
 assert.deepEqual(messages.map(m=>[m.role,m.content]),[['user','hello world'],['assistant','Hi there']]);assert.ok(renders>=3);assert.ok(statuses.length);
});
test('normal realtime close retires only an observed terminal receipt',async()=>{
 const source=fs.readFileSync(path.join(root,'advanced.js'),'utf8'),calls=[];let count=0;
 const ctx=vm.createContext({StarProviderOperations:{query:async()=>{calls.push('query');return {operationState:++count===1?'SENT':'COMPLETED'}},acknowledge:()=>calls.push('ack'),markUnknown:()=>calls.push('unknown')},setTimeout:fn=>{fn();return 1;}});
 vm.runInContext(section(source,'async function settleRealtimeReceipt(', 'function endRealtime('),ctx);await vm.runInContext("settleRealtimeReceipt('id',()=>true)",ctx);assert.deepEqual(calls,['query','query','ack']);
 calls.length=0;ctx.StarProviderOperations.query=async()=>{calls.push('query');throw Error('network')};await vm.runInContext("settleRealtimeReceipt('id',()=>true)",ctx);assert.equal(calls.filter(x=>x==='query').length,6);assert.equal(calls.at(-1),'unknown');
});

 test('streaming transcript may arrive before speech detection without duplicating the user turn',()=>{
 const source=fs.readFileSync(path.join(root,'advanced.js'),'utf8'),messages=[];
 const ctx=vm.createContext({rt:{transcription:false,ignoredResponses:new Set(),transcripts:new Map(),liveTurns:[],responding:false,playing:new Set(),audio:{currentTime:0}},t:x=>x,
  realtimeState(){},realtimeNotice(){},realtimeUi(){},endRealtime(){},stopPlayback(){},queueRender(){},playAudio(){},addRtMessage:(role,content)=>{const m={role,content};messages.push(m);return m;}});
 vm.runInContext(section(source,'function finishRealtimeMapReply(state){','function interruptRealtime(){'),ctx);
 vm.runInContext(section(source,'function rtEvent(event){',"$('connectRealtime').onclick"),ctx);
 vm.runInContext("rtEvent({type:'conversation.item.input_audio_transcription.delta',item_id:'s1',delta:'说话'});rtEvent({type:'input_audio_buffer.speech_started',item_id:'s1'});rtEvent({type:'conversation.item.input_audio_transcription.completed',item_id:'s1',transcript:'说话内容'});",ctx);
 assert.deepEqual(messages.map(m=>[m.role,m.content]),[['user','说话内容']]);
 });

test('voice cards preserve bounded visual data and reject invalid bar values',()=>{
 const steps={version:1,kind:'steps',title:'循环',items:[{label:'蒸发',detail:'水变成水蒸气'},{label:'凝结',detail:'形成水滴'}]};
 const bars={version:1,kind:'bars',title:'Comparison',unit:'kg',items:[{label:'A',value:0},{label:'B',value:24}]};
 assert.match(visuals.voiceVisual(JSON.stringify(steps)).block,/star-explain/);
 assert.deepEqual(visuals.validateExplanation(JSON.stringify(bars)),bars);
 assert.equal(visuals.voiceVisual(JSON.stringify({...bars,items:[{label:'A',value:-2},bars.items[1]]})),null);
 assert.equal(visuals.voiceVisual(JSON.stringify({...steps,items:Array(9).fill(steps.items[0])})),null);
});

test('first-party visualization questions qualify for local examples without overriding custom requests',()=>{
 for(const question of ['你是如何做到可视化的','你是怎么做到这种可视化的？','Murmwick 的可视化怎么实现？']){
  assert.equal(visuals.visualizationWorkflowLanguage(question),'zh');
 }
 assert.equal(visuals.visualizationWorkflowLanguage('How do you render these visualizations in this chat?'),'en');
 for(const question of ['用一句话说你是如何做到可视化的','你是如何做到可视化的？不要表格','如何在 Python 里实现可视化？','What is a bar chart?']){
  assert.equal(visuals.visualizationWorkflowLanguage(question),'');
 }
});

test('flow diagrams accept bounded stages with user-readable details',()=>{
 const flow={version:1,kind:'flow',title:'Pipeline',items:[{label:'Input',detail:'Read the data'},{label:'Render',detail:'Draw the chart'}]};
 assert.deepEqual(visuals.validateExplanation(JSON.stringify(flow)),flow);
 assert.equal(visuals.validateExplanation(JSON.stringify({...flow,items:[{label:'Missing details'},flow.items[1]]})),null);
 assert.equal(visuals.validateExplanation(JSON.stringify({...flow,items:Array(9).fill(flow.items[0])})),null);
});
test('a signed trend chart is shared by written replies and voice cards',()=>{
 const trend={version:1,kind:'line',title:'Change over time',cue:'Here is the trend',unit:'min',
  items:[{label:'8 AM',value:-4},{label:'9 AM',value:0},{label:'10 AM',value:6}]};
 const json=JSON.stringify(trend);
 assert.deepEqual(visuals.validateExplanation(json),trend);
 assert.match(visuals.voiceVisual(json).block,/star-explain/);
 assert.equal(visuals.validateExplanation(JSON.stringify({...trend,items:[{label:'A',value:null},trend.items[0]]})),null);
 assert.equal(visuals.validateExplanation(JSON.stringify({...trend,items:[{label:'A',value:1e13},trend.items[0]]})),null);
 const createElement=tag=>({tag,children:[],attributes:{},classList:{add(){}},
  setAttribute(key,value){this.attributes[key]=String(value);},append(...nodes){this.children.push(...nodes);}});
 const ctx=vm.createContext({document:{createElement,createElementNS:(_namespace,tag)=>createElement(tag)}});
 vm.runInContext(fs.readFileSync(path.join(root,'visuals.js'),'utf8'),ctx);
 let panel;
 ctx.StarVisuals.enhance({querySelectorAll:()=>[{textContent:json,classList:{contains:()=>false},
  parentElement:{replaceWith:node=>{panel=node;}}}]});
 const chart=panel.children.find(node=>node.tag==='svg');
 const dots=chart.children.filter(node=>node.tag==='circle');
 assert.equal(dots.length,3);
 assert.ok(Number(dots[0].attributes.cy)>Number(dots[2].attributes.cy));
 assert.match(panel.children.find(node=>node.tag==='details').children[1].children[0].textContent,/8 AM.*-4 min/);
});

test('a reply simulation recalculates its display from bounded data and resets to the initial values',()=>{
 const spec={version:1,kind:'simulation',title:'Illustration',description:'Illustrative inputs',outputLabel:'Score',unit:'%',base:10,
  inputs:[{label:'Confidence',min:0,max:100,value:40,step:1,weight:0.5}],thresholds:[{minimum:50,label:'Review'}]};
 assert.deepEqual(visuals.validateExplanation(JSON.stringify(spec)),spec);
 assert.equal(visuals.validateExplanation(JSON.stringify({...spec,inputs:[{...spec.inputs[0],step:0}]})),null);
 const document={createElement:tag=>({tag,children:[],append(...nodes){this.children.push(...nodes);},setAttribute(){},addEventListener(name,fn){this[name]=fn;}})};
 const context=vm.createContext({document});
 vm.runInContext(fs.readFileSync(path.join(root,'visuals.js'),'utf8'),context);
 let panel;
 context.placeholder={textContent:JSON.stringify(spec),classList:{contains:()=>false},parentElement:{replaceWith:value=>{panel=value;}}};
 vm.runInContext('StarVisuals.enhance({querySelectorAll:()=>[placeholder]})',context);
 const slider=panel.children[2].children[0].children[1],output=panel.children[3],reset=panel.children[4];
 assert.match(output.textContent,/30/);
 slider.value='80';slider.input();assert.match(output.textContent,/50.*Review/);
 reset.onclick();assert.match(output.textContent,/30/);assert.doesNotMatch(output.textContent,/Review/);
});

test('voice visuals follow their spoken section and merge across the tool continuation',()=>{
 const source=fs.readFileSync(path.join(root,'advanced.js'),'utf8'),messages=[];
 const state={transcription:false,currentResponse:'current',ignoredResponses:new Set(['interrupted'])};
 const ctx=vm.createContext({rt:state,StarVisuals:visuals,t:x=>x,queueRender(){},realtimeState(){},
  finishRealtimeMapReply(){},addRtMessage(role,content){const message={role,content};messages.push(message);return message;}});
 vm.runInContext(section(source,'function rtEvent(event){',"$('connectRealtime').onclick"),ctx);
 const first=JSON.stringify({...scene,kind:'diagram',cue:'第一部分'});
 const second=JSON.stringify({version:1,kind:'bars',title:'Comparison',cue:'第二部分',items:[{label:'A',value:4},{label:'B',value:8}]});
 for(const response_id of ['interrupted','old','current'])ctx.rtEvent({type:'murmwick.explanation',response_id,spec:first});
 ctx.rtEvent({type:'murmwick.explanation',response_id:'current',spec:second});
 ctx.rtEvent({type:'murmwick.explanation',response_id:'current',spec:'invalid'});
 ctx.rtEvent({type:'response.created',response:{id:'speech'},visual_parent_response_id:'current'});
 ctx.rtEvent({type:'response.output_audio_transcript.delta',response_id:'speech',delta:'第一部分说明了波。第二部分比较两项。谢谢。'});
 assert.equal(messages.length,1);
 assert.equal(messages[0].voiceVisuals.length,2);
 assert.match(messages[0].content,/第一部分说明了波。\n\n```star-visual[\s\S]+第二部分比较两项。\n\n```star-explain[\s\S]+谢谢。/);
});
test('Live voice keeps visuals with the relevant turn and ignores stale delegations',()=>{
 const source=fs.readFileSync(path.join(root,'advanced.js'),'utf8'),messages=[];
 const state={model:{id:'gpt-live-1'},transcription:false};
 const ctx=vm.createContext({rt:state,current:{messages},StarVisuals:visuals,t:x=>x,queueRender(){},
  addRtMessage(role,content){const message={role,content};messages.push(message);return message;}});
 vm.runInContext(section(source,'function rtEvent(event){',"$('connectRealtime').onclick"),ctx);
 const spec=JSON.stringify({...scene,kind:'diagram',cue:'波'});
 ctx.rtEvent({type:'session.input_transcript.delta',delta:'说明波',start_ms:100,end_ms:500});
 ctx.rtEvent({type:'murmwick.explanation',offset_ms:600,spec});
 ctx.rtEvent({type:'session.output_transcript.delta',delta:'看这个波。继续讲。',start_ms:800,end_ms:1400});
 ctx.rtEvent({type:'session.input_transcript.delta',delta:'新问题',start_ms:1700,end_ms:2000});
 ctx.rtEvent({type:'murmwick.explanation',offset_ms:1200,spec});
 assert.equal(messages.length,3);
 assert.match(messages[1].content,/看这个波。\n\n```star-visual[\s\S]+继续讲。/);
 assert.equal(state.pendingLiveVisuals.length,0);
});

test('Live splits a short interjection after a finished sentence and files a late figure under its earlier answer',()=>{
 const source=fs.readFileSync(path.join(root,'advanced.js'),'utf8'),messages=[];
 const state={model:{id:'gpt-live-1.1'},transcription:false};
 const ctx=vm.createContext({rt:state,StarVisuals:visuals,t:x=>x,queueRender(){},
  addRtMessage(role,content){const message={role,content};messages.push(message);return message;}});
 vm.runInContext(section(source,'function rtEvent(event){',"$('connectRealtime').onclick"),ctx);
 const input=(delta,start_ms,end_ms)=>ctx.rtEvent({type:'session.input_transcript.delta',delta,start_ms,end_ms});
 const answer=(delta,start_ms,end_ms)=>ctx.rtEvent({type:'session.output_transcript.delta',delta,start_ms,end_ms});
 input('先用十分钟。',100,1200);
 answer('先解释十分钟的例子。',700,2350);
 input('先停一下，改用六分钟。',2000,3000);
 answer('六分钟是十八人。',3300,4600);
 input('现在改为五人每分钟。',6500,6900);
 answer('新结果是三十人。',7050,7700);
 ctx.rtEvent({type:'murmwick.explanation',offset_ms:3000,spec:JSON.stringify({...scene,kind:'diagram',title:'Six minutes'})});
 assert.deepEqual(messages.map(message=>message.role),['user','assistant','user','assistant','user','assistant']);
 assert.equal(messages[3].voiceVisuals?.length,1);
 assert.match(messages[3].content,/Six minutes/);
 assert.equal(messages[5].voiceVisuals,undefined);
});

test('Live immediately frees pending visual slots on each correction and keeps timed cards received before the transcript',()=>{
 const source=fs.readFileSync(path.join(root,'advanced.js'),'utf8'),messages=[];
 const state={model:{id:'gpt-live-1.1'},transcription:false};
 const ctx=vm.createContext({rt:state,current:{messages},StarVisuals:visuals,t:x=>x,queueRender(){},
  addRtMessage(role,content){const message={role,content};messages.push(message);return message;}});
 vm.runInContext(section(source,'function rtEvent(event){',"$('connectRealtime').onclick"),ctx);
 const tell=(type,delta,start_ms,end_ms)=>ctx.rtEvent({type,delta,start_ms,end_ms});
 const card=(title,offset_ms)=>ctx.rtEvent({type:'murmwick.explanation',offset_ms,spec:JSON.stringify({...scene,kind:'diagram',title})});
 card('Received first',450);
 tell('session.input_transcript.delta','First question',100,370);
 for(let i=1;i<visuals.maxVisuals;i++)card('Old visual '+i,450+i);
 assert.equal(state.pendingLiveVisuals.length,visuals.maxVisuals);
 tell('session.input_transcript.delta','Changed question',5000,5700);
 card('Correct visual',5800);
 tell('session.output_transcript.delta','The corrected answer.',6000,6500);
 assert.equal(state.pendingLiveVisuals.length,0);
 assert.match(messages.at(-1).content,/Correct visual/);
 assert.doesNotMatch(messages.at(-1).content,/Received first|Old visual/);
});

test('missing voice cues use labels, titles, and descriptions to place distinct English figures',()=>{
 const lens=visuals.voiceVisual(JSON.stringify({...scene,title:'Image on a screen',cue:'A real image forms here',
  description:'The rays converge behind the lens',objects:[{type:'arrow',x:10,y:20,x2:100,y2:20,label:'converging rays'}]}));
 const mirror=visuals.voiceVisual(JSON.stringify({...scene,title:'Looking in glass',cue:'Now for your reflection',
  description:'The reflected light appears to come from behind the mirror.',objects:[{type:'text',x:10,y:20,text:'virtual image'}]}));
 const transcript='Here is the big picture. With the lens, converging rays meet on a screen. Reflected light appears to come from behind the mirror and makes a virtual image. The examples help us compare the cases.';
 const result=visuals.placeVoiceVisuals(transcript,[lens,mirror]);
 assert.match(result,/converging rays meet on a screen\.\n\n```star-visual[\s\S]+Reflected light appears to come from behind the mirror and makes a virtual image\.\n\n```star-visual[\s\S]+The examples/);
 assert.ok(result.indexOf(lens.block)<result.indexOf(mirror.block));
});

test('Chinese voice figures find related speech even when the model paraphrases both cues',()=>{
 const up=visuals.voiceVisual(JSON.stringify({version:1,kind:'steps',title:'水进入大气',cue:'图卡一向上走',items:[
  {label:'蒸腾',detail:'植物叶片释放水汽'},{label:'蒸发',detail:'液态水变成水蒸气'}]}));
 const down=visuals.voiceVisual(JSON.stringify({version:1,kind:'steps',title:'水回到地表',cue:'图卡二向下走',items:[
  {label:'凝结',detail:'小水滴汇聚成云'},{label:'降水',detail:'下雨时水回到地面'}]}));
 const transcript='我们分两段来看。首先地表的水蒸发，植物也会蒸腾。冷空气让水汽凝结，形成云和降水。这个循环持续进行。';
 const result=visuals.placeVoiceVisuals(transcript,[up,down]);
 assert.match(result,/植物也会蒸腾。\n\n```star-explain[\s\S]+形成云和降水。\n\n```star-explain[\s\S]+这个循环持续进行。/);
 assert.ok(result.indexOf(up.block)<result.indexOf(down.block));
});

test('unmatched visuals spread across speech and exact cues still win over stronger keywords',()=>{
 const cards=['Zirconium','Alabaster','Quartzite'].map(title=>visuals.voiceVisual(JSON.stringify({...scene,title,description:'Minerals under magnification'})));
 const transcript='I will introduce the topic. Start by listing the practical problems people face. Next we can build a fairly detailed solution. A short conclusion makes the final point.';
 const result=visuals.placeVoiceVisuals(transcript,cards);
 assert.ok(result.indexOf(cards[0].block)<result.indexOf('Next we'));
 assert.ok(result.indexOf(cards[1].block)<result.indexOf('A short conclusion'));
 assert.equal((result.match(/```star-visual/g)||[]).length,3);
 const anchored=visuals.voiceVisual(JSON.stringify({...scene,title:'Practical problems people face',cue:'A short conclusion'}));
 assert.ok(visuals.placeVoiceVisuals(transcript,[anchored]).indexOf(anchored.block)>transcript.indexOf('the final point'));
});
