const {test}=require('node:test'),assert=require('node:assert/strict'),fs=require('node:fs'),path=require('node:path'),vm=require('node:vm');
const source=fs.readFileSync(path.join(__dirname,'../../main/webapp/personalization.js'),'utf8');
const owner='owner@example.test';
const textFile={id:'guide',name:'Radiomics protocol.txt',mime:'text/plain',size:300,trashed:false};
function fixture(files=[],stored=new Map()){
 const nodes=new Map(),calls=[];
 function $(id){
  if(!nodes.has(id)){
   const children={strong:{},small:{}};
   nodes.set(id,{dataset:{},addEventListener(name,fn){this[name]=fn;},querySelector:tag=>children[tag]});
  }
  return nodes.get(id);
 }
 const context=vm.createContext({
  $,document:{addEventListener(){}},setTimeout,clearTimeout,TextDecoder,Uint8Array,atob,
  t:(key,topic)=>topic?key.replace('{0}',topic):key,refreshSearchControls(){},cloudReady:true,busy:false,
  accountEmail:owner,accountIdentityRevision:4,chats:[{title:'Radiomics project',messages:[{}]}],
  StarStore:{preference:(key,fallback)=>stored.get(key)??fallback,write(key,value){stored.set(key,value);return true;}},
  async sendWorkspaceRequest(body,email,revision,quiet){
   calls.push({body,email,revision,quiet});
   if(body.action==='listFiles')return {files};
   return {mime:'text/plain',data:Buffer.from(body.id==='guide'?'Radiomics protocol calls for consistent scan settings.':'Unrelated notes.').toString('base64')};
  }
 });
 const api=vm.runInContext(source+'\nStarPersonalization',context);
 return {api,context,calls,$};
}

test('new choices default on and an off choice survives a new page',()=>{
 const stored=new Map(),f=fixture([],stored);
 for(const id of ['suggestedPrompts','webSearch','librarySearch'])assert.equal(f.$(id).checked,true);
 for(const id of ['suggestedPrompts','webSearch','librarySearch']){f.$(id).checked=false;f.$(id).change();}
 assert.equal(f.$('suggestionPrompts').hidden,true);
 const next=fixture([],stored);
 for(const id of ['suggestedPrompts','webSearch','librarySearch'])assert.equal(next.$(id).checked,false);
 assert.equal(fixture([],new Map([['webSearch',false]])).$('webSearch').checked,false);
});

test('suggestions use loaded chat titles and eligible Library files',async()=>{
 const f=fixture([textFile]);
 f.api.renderSuggestions();
 await new Promise(resolve=>setImmediate(resolve));
 assert.match(f.$('suggestedChat').dataset.prompt,/Radiomics project/);
 assert.match(f.$('suggestedFile').dataset.prompt,/Radiomics protocol\.txt/);
 assert.equal(f.$('ideaPrompt').hidden,true);
 assert.equal(f.$('writingPrompt').hidden,true);
 assert.deepEqual(f.calls.map(call=>call.body.action),['listFiles']);
 f.$('librarySearch').checked=false;f.$('librarySearch').change();
 assert.equal(f.$('suggestedFile').hidden,true);
 assert.equal(f.$('suggestedFile').dataset.prompt,'');
});

test('Library search resolves only pertinent active text excerpts for the original account',async()=>{
 const f=fixture([{...textFile,id:'other',name:'other.txt'},textFile,{...textFile,id:'trash',trashed:true},{...textFile,id:'pdf',mime:'application/pdf'}]);
 const result=await f.api.libraryExcerpts('What does the radiomics protocol say?',owner,4,()=>true);
 assert.equal(result.length,1);
 assert.equal(result[0].file,textFile.name);
 assert.match(result[0].excerpt,/consistent scan settings/);
 assert(f.calls.every(call=>call.email===owner&&call.revision===4&&call.quiet));
 assert.deepEqual(f.calls.map(call=>call.body.id).filter(Boolean),['guide','other']);
 f.$('librarySearch').checked=false;
 assert.equal((await f.api.libraryExcerpts('Radiomics protocol',owner,4,()=>true)).length,0);
 assert.equal(f.calls.length,3);
});

test('an account change while fetching Library metadata prevents file reads',async()=>{
 const f=fixture([textFile]);
 const lookup=f.api.libraryExcerpts('Radiomics protocol',owner,4,()=>true);
 f.context.accountIdentityRevision++;
 assert.equal((await lookup).length,0);
 assert.deepEqual(f.calls.map(call=>call.body.action),['listFiles']);
});
