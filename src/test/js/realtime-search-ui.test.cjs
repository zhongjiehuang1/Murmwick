const {test}=require('node:test'),assert=require('node:assert/strict'),fs=require('node:fs'),path=require('node:path'),vm=require('node:vm');
const web=path.join(__dirname,'../../main/webapp');
const app=fs.readFileSync(path.join(web,'app.js'),'utf8');
function controlsFor(model,task){
 const controls={task:{value:task},webSearch:{checked:true},searchHelp:{}};
 const context=vm.createContext({selectedModel:()=>model,realtimeActive:false,t:x=>x,$:id=>controls[id]});
 vm.runInContext(app.slice(app.indexOf('function webSearchSupported()'),app.indexOf('function configureTask(')),context);
 return {controls,context,run:script=>vm.runInContext(script,context)};
}
test('Web search is a default-on switch in Personalization, away from the composer',()=>{
 const html=fs.readFileSync(path.join(web,'index.html'),'utf8');
 const start=html.indexOf('<dialog id="personalizationDialog"'),end=html.indexOf('</dialog>',start);
 assert.match(html.slice(start,end),/id="webSearch" type="checkbox" class="personalization-switch" role="switch" aria-describedby="searchHelp" checked/);
 assert.doesNotMatch(html.slice(0,start),/id="webSearch"/);
});
test('GPT Live supports search and active sessions disclose when changes apply',()=>{
 const {controls,context,run}=controlsFor({provider:'openai',id:'gpt-live-1.1',outputs:['audio']},'realtime');
 assert.equal(run('webSearchSupported()'),true);
 run('refreshSearchControls()');assert.doesNotMatch(controls.searchHelp.textContent,/下次语音连接/);
 context.realtimeActive=true;
 run('refreshSearchControls()');assert.match(controls.searchHelp.textContent,/下次语音连接/);
});
test('routing leaves search off for transcription, unsupported chat and image models',()=>{
 for(const [model,task] of [[{provider:'openai',id:'gpt-live-transcribe',outputs:['text']},'realtime'],
  [{provider:'other',id:'live',outputs:['audio']},'realtime'],[{provider:'openai',id:'gpt-image-2.6-sunburst'},'image']]){
  const {run,controls}=controlsFor(model,task);assert.equal(run('webSearchSupported()'),false);
  assert.equal(controls.webSearch.checked,true);
 }
});
test('regular OpenAI chat routes the stored choice to the supported model',()=>{
 const {run,controls}=controlsFor({provider:'openai',id:'gpt-6.2-sol',outputs:['text']},'chat');
 assert.equal(run("webSearchSupported()&&$('webSearch').checked"),true);
 controls.webSearch.checked=false;
 assert.equal(run("webSearchSupported()&&$('webSearch').checked"),false);
});
