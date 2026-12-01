'use strict';
let accountEmail='',accountDisplayName='',accountKeyRing=[],reauthEmail='',accountIdentityRevision=0,lastDisplayedAccount='';
let accountAvatarData='',accountAvatarVersion=0,accountAvatarSaving=false;
let accountSigningIn=false,accountSigningOut=false,accountPhase='';
function notifyAccountContext(){document.dispatchEvent(new CustomEvent('murmwick:account-changed'));}
const pendingAccountOperations=new Map();
// These small POSTs share the entry's account-request slot. Preserve their
// order and discard queued requests if the signed-in identity has changed.
let accountPostTail=Promise.resolve();
function sendAccountPost(url,options){
 const owner=accountEmail, revision=accountIdentityRevision;
 const pending=accountPostTail.then(()=>{
  if(owner!==accountEmail || revision!==accountIdentityRevision)throw Error(t('账户已更改，请刷新后重试。'));
  return fetch(url,options);
 });
 accountPostTail=pending.then(()=>{},()=>{});
 return pending;
}
async function accountRequest(body,resolveKnown=true){
 if(!window.MurmwickDesktopConnection?.pending&&['login','logout','changePassword'].includes(body.action)){accountWorkspaceBootstrap=null;accountIdentityRevision++;if(body.action!=='logout')notifyAccountContext();if(typeof clearGeneratedPreviews==='function')clearGeneratedPreviews();}
 const mutation=['login','changePassword','addKey','selectKey','deleteKey','setAvatar'].includes(body.action);let pendingKey;
 function retire(){if(pendingKey){pendingAccountOperations.delete(pendingKey);try{sessionStorage.removeItem(pendingKey);}catch{}}}
 const mode=value=>['dual','single'].includes(value);
 if(mutation&&!body.operationId){
  // Persist only an opaque request identity, never a password/API key or hash.
  pendingKey='murmwick.account-operation.'+encodeURIComponent(JSON.stringify({owner:body.action==='login'?String(body.email||'').trim().toLowerCase():accountEmail,action:body.action,provider:body.provider||'',label:body.label||'',id:body.id||''}));
  let operation=pendingAccountOperations.get(pendingKey)||sessionStorage.getItem(pendingKey);
  if(operation&&!/^[0-9a-f-]{36}$/.test(operation))throw Error('The original account request identity is invalid. No new operation was sent.');
  if(!operation)operation=crypto.randomUUID();
  sessionStorage.setItem(pendingKey,operation);if(sessionStorage.getItem(pendingKey)!==operation)throw Error('Account request identity storage is unavailable. No operation was sent.');
  pendingAccountOperations.set(pendingKey,operation);body={...body,operationId:operation};
 }
 async function queryKnown(){
  if(body.action==='login'){
   const response=await sendAccountPost('api/account',{method:'POST',headers:{'Content-Type':'application/json','X-Murmwick-Client':'web'},body:JSON.stringify({action:'loginStatus',email:body.email,operationId:body.operationId})}),known=await response.json();
   if(response.ok&&known.operationId===body.operationId&&known.state==='COMMITTED'&&[200,401,429].includes(known.status)&&mode(response.headers?.get('X-Four-Project-Durability')))return known;
  }else if(typeof workspaceRequest==='function'){
   const known=await workspaceRequest({action:'requestStatus',operationId:body.operationId});
   if(known.operationId===body.operationId&&known.state==='COMMITTED'&&mode(known.confirmedDurability)&&Number.isInteger(known.status)&&(known.status>=200&&known.status<300||[400,403,429].includes(known.status)))return known;
  }
  return null;
 }
 try{
  const owner=accountEmail, epoch=accountIdentityRevision;
  const options={method:'POST',headers:{'Content-Type':'application/json','X-Murmwick-Client':'web'},body:JSON.stringify(body.action==='login'?body:{...body,expectedEmail:owner})};
  let r=await sendAccountPost('api/account',options);
  if(body.action==='logout'||body.action==='setAvatar'){
   for(let attempt=0;r.status===429 && attempt<3;attempt++){
    const info=await r.clone().json().catch(()=>null);
    if(body.action==='setAvatar'){
     if(info?.operationState!=='NOT_STARTED'||!['AVATAR_BUSY','MEMORY_BUSY','ATOMIC_WRITER_BUSY'].includes(info.code))break;
    }else if(info && !['SERVER_BUSY','MEMORY_BUSY','ATOMIC_WRITER_BUSY'].includes(info.code))break;
    const retry=Number(r.headers.get('Retry-After'));
    await new Promise(resolve=>setTimeout(resolve,1000*(retry>0 && retry<=10?retry:attempt+1)));
    if(accountEmail!==owner || accountIdentityRevision!==epoch)throw Error(t('账户已更改，请刷新后重试。'));
    r=await sendAccountPost('api/account',options);
   }
  }
  const d=await r.json();
  const confirmed=mutation&&d.operationId===body.operationId&&d.operationState==='COMMITTED'&&mode(r.headers?.get('X-Four-Project-Durability'));
  if(!r.ok){
   if(confirmed)retire();
   if(['CLUSTER_UNAVAILABLE','OPERATION_PENDING'].includes(d.code)&&typeof setClusterAvailability==='function')setClusterAvailability(false);
   const error=Error(['CLUSTER_UNAVAILABLE','OPERATION_PENDING'].includes(d.code)?t('服务器故障，请等待恢复'):(d.error||d.message||'Account request failed'));error.status=r.status;error.code=d.code;error.operationState=d.operationState;error.confirmed=confirmed;throw error;
  }
  if(mutation&&!confirmed){const error=Error('The account operation is not durably confirmed. Keep its original request identity.');error.status=503;error.code='OPERATION_PENDING';throw error;}
  if(confirmed)retire();if(body.action==='login'&&d.ok===false){const error=Error(t('登录状态已结束，请重新登录原账户。'));error.status=401;error.code=d.code;throw error;}return d;
 }catch(error){
  error.operationId=body.operationId;
  // A changed payload may get a new ID only after the original outcome is proven.
  if(mutation&&body.operationId&&error.code==='OPERATION_CONFLICT'&&resolveKnown){
   let known;try{known=await queryKnown();}catch{}
   if(known){retire();const next={...body};delete next.operationId;return accountRequest(next,false);}
  }
  if(mutation&&body.action!=='login'&&body.operationId&&(!error.status||error.status>=500)){
   let known;try{known=await queryKnown();}catch{}
   if(known){retire();if(known.status>=200&&known.status<300)return known.result;const failure=Error(known.result?.error||'The original account request completed with a known failure.');failure.status=known.status;failure.operationId=body.operationId;failure.operationState='COMMITTED';failure.confirmed=true;throw failure;}
  }
  // Authentication/conflict errors do not prove an earlier request rolled back.
  throw error;
 }
}

let accountRestoreFlight=null,accountWorkspaceBootstrap=null;
function consumeWorkspaceBootstrap(){const value=accountWorkspaceBootstrap;accountWorkspaceBootstrap=null;return value&&value.email===accountEmail&&value.epoch===accountIdentityRevision?value.page:null;}
function restoreAccount(bootstrap=false){
 const epoch=accountIdentityRevision;
 if(accountRestoreFlight?.epoch===epoch&&accountRestoreFlight.bootstrap===bootstrap)return accountRestoreFlight.promise;
 accountWorkspaceBootstrap=null;
 const flight={epoch,bootstrap},avatarVersion=accountAvatarVersion;
 flight.promise=(async()=>{
 try {const r=await fetch(bootstrap?'api/account?bootstrap=1':'api/account',{cache:'no-store'});if(!r.ok)return false;const data=await r.json();if(epoch!==accountIdentityRevision||accountRestoreFlight!==flight)return false;if(accountEmail&&(!data.signedIn||data.email!==accountEmail)){requestReauthentication(accountEmail);return false;}accountWorkspaceBootstrap=null;const durability=r.headers?.get('X-Four-Project-Durability');if(bootstrap&&data.signedIn&&data.workspaceBootstrap){if(!['dual','single'].includes(durability))return false;accountWorkspaceBootstrap={email:data.email,epoch,page:{...data.workspaceBootstrap,confirmedDurability:durability}};}accountEmail=data.signedIn?data.email:'';accountDisplayName=data.signedIn&&typeof data.displayName==='string'?data.displayName:'';accountKeyRing=data.keyRing||[];if(avatarVersion===accountAvatarVersion)accountAvatarData=data.signedIn&&typeof data.avatar==='string'?data.avatar:'';StarStore.setGuestMode(!data.signedIn);if(data.signedIn){keys.clear();for(const [p,k] of Object.entries(data.keys||{}))keys.set(p,k);StarStore.saveKeys(keys);}accountDisplay();if(typeof StarSessionIdle!=='undefined')StarSessionIdle.sync();return Boolean(data.signedIn);}catch{return false;}
 })().finally(()=>{if(accountRestoreFlight===flight)accountRestoreFlight=null;});
 accountRestoreFlight=flight;return flight.promise;
}
function localizedAccountName(name){if(language!=='zh')return name;switch(name){case 'Zhongjie Huang':return '黄中杰';case 'Rong Huang':return '黄蓉';default:return name;}}
function setAccountMenu(open){
 const menu=$('accountMenu'),button=$('accountButton');
 menu.hidden=!open;
 if(accountEmail)button.setAttribute('aria-expanded',String(open));
 else button.removeAttribute('aria-expanded');
}
function renderAccountAvatars(){
 // The account identity gives both avatar surfaces the same design across sessions.
 let seed=0x811c9dc5;
 for(const char of accountEmail)seed=Math.imul(seed^char.codePointAt(0),0x01000193);
 for(const id of ['accountAvatar','personalizationAvatar']){
  const avatar=$(id);avatar.hidden=!accountEmail;avatar.replaceChildren();
  delete avatar.dataset.tint;
  delete avatar.dataset.pattern;
  if(!accountEmail)continue;
  if(accountAvatarData){
   const img=document.createElement('img');img.alt='';img.src=`data:image/jpeg;base64,${accountAvatarData}`;avatar.append(img);
  }else{
   avatar.dataset.tint=String(seed&7);
   avatar.dataset.pattern=String((seed>>>8)&7);
  }
 }
 $('resetAccountAvatar').hidden=!accountAvatarData;
}
function accountDisplay(){
 if(lastDisplayedAccount!==accountEmail){
  lastDisplayedAccount=accountEmail;setAccountMenu(false);
  if(!accountEmail&&$('personalizationDialog').open)$('personalizationDialog').close();
  notifyAccountContext();if(typeof queueRender==='function')queueRender();
 }
 const signed=Boolean(accountEmail),name=localizedAccountName(accountDisplayName);
 $('accountLabel').textContent=signed?(name||accountEmail):t('登录');
 if(signed)$('accountButton').setAttribute('aria-expanded',String(!$('accountMenu').hidden));
 $('accountProfile').textContent=name?`${name} · ${accountEmail}`:accountEmail;
 $('accountLogout').hidden=!signed;$('accountSaveKey').hidden=!signed;$('openLibrary').hidden=!signed;
 $('openGuestPersonalization').hidden=signed;
 $('privacyHeading').textContent=signed?t('账户空间'):t('访客会话');
 $('privacyDetail').textContent=signed?t('聊天和已保存的密钥存放在账户中'):t('登录后可将聊天和文件保存到账户');
 $('setupKeyHelp').textContent=signed?t('在官方控制台创建 API 密钥并粘贴。要长期保存，请在账户密钥管理中保存。'):t('在官方控制台创建 API 密钥并粘贴。密钥在本标签页刷新后保留，关闭后无法再访问。');
 renderAccountAvatars();
}
const accountPhases={login:'正在登录…',load:'正在加载账户…',chats:'正在加载你的对话…',save:'正在保存更改…',logout:'正在退出登录…'};
function setAccountPhase(phase){
 accountPhase=phase;
 const progress=$('accountProgress'),dialog=$('accountDialog');
 const label=phase?t(accountPhases[phase]):'';
 progress.hidden=!phase||dialog.open||$('accountSettings').open;
 progress.textContent=label;
 $('accountSubmit').disabled=accountSigningIn||(typeof clusterAvailable!=='undefined'&&!clusterAvailable);
 $('accountSubmit').textContent=accountSigningIn?label:t('登录');
 $('accountForm').setAttribute('aria-busy',String(accountSigningIn));
 $('accountClose').disabled=accountSigningIn;
 $('accountLogout').disabled=accountSigningOut;
 $('accountLogout').textContent=accountSigningOut?label:t('退出登录');
 $('closeAccountSettings').disabled=accountSigningOut;
 $('accountButton').disabled=accountSigningIn||accountSigningOut;
}
function refreshAccountConnection(){
 if(ready){$('apiKey').value=keys.get($('provider').value)||'';if(typeof refreshConnectionSummary==='function')refreshConnectionSummary();}
 updateConnection();
}
function requestReauthentication(email,voiceInterrupted=false){if(!email||email!==accountEmail||accountSigningOut)return;reauthEmail=email;setAccountMenu(false);showError(t('登录状态已结束。请重新登录原账户以保存当前页面的更改，暂时不要刷新。'));$('accountEmail').value=email;$('accountPassword').value='';$('accountError').textContent=t(voiceInterrupted?'登录状态已结束，实时语音可能中断；请重新登录原账户。':'登录状态已结束，请重新登录原账户。');if(!$('accountDialog').open)$('accountDialog').showModal();}
$('accountButton').onclick=()=>{
 if(accountSigningIn||accountSigningOut)return;
 if(accountEmail){setAccountMenu($('accountMenu').hidden);return;}
 $('accountError').textContent='';$('accountDialog').showModal();$('accountEmail').focus({preventScroll:true});
};
document.addEventListener('pointerdown',event=>{if(!$('accountMenu').hidden&&!$('accountSwitcher').contains(event.target))setAccountMenu(false);});
document.addEventListener('keydown',event=>{if(event.key==='Escape'&&!$('accountMenu').hidden){setAccountMenu(false);$('accountButton').focus({preventScroll:true});}});
$('accountDialog').oncancel=event=>{if(accountSigningIn)event.preventDefault();};
$('accountClose').onclick=()=>$('accountDialog').close();
$('accountForm').onsubmit=async event=>{
 event.preventDefault();
 if(accountSigningIn||accountSigningOut)return;
 const dialog=$('accountDialog'),priorKeys=new Map(keys),email=$('accountEmail').value,password=$('accountPassword').value;
 const original=reauthEmail,guest=accountEmail?[]:chats;
 accountSigningIn=true;$('accountError').textContent='';setAccountPhase('login');
 try{
  if(original&&email.trim().toLowerCase()!==original.toLowerCase())throw Error(t('请使用原账户重新登录，以保存当前页面的更改。'));
  await accountRequest({action:'login',email:original||email,password});
  $('accountPassword').value='';
  if(window.MurmwickDesktopConnection?.pending){dialog.close();await window.MurmwickDesktopConnection.refresh();return;}
  setAccountPhase('load');
  if(!await restoreAccount(!original)||original&&accountEmail!==original)throw Error(t('无法恢复账户，请重试。'));
  if(original){
   cloudFailed=false;setAccountPhase('save');await saveCloudChats();reauthEmail='';dialog.close();showError('');
  }else{
   cloudHydrating=true;updateConnection();dialog.close();setAccountPhase('chats');
   await accountChatsOnLogin(guest);
  }
  refreshAccountConnection();
  if(typeof StarPersonalization!=='undefined')StarPersonalization.renderSuggestions();
  if(typeof StarSessionIdle!=='undefined'){StarSessionIdle.notice('登录成功');StarSessionIdle.changed();}
 }catch(error){
  if(!original&&accountEmail&&!cloudReady){
   try{await accountRequest({action:'logout'});}catch{}
   accountEmail='';accountDisplayName='';accountKeyRing=[];accountAvatarData='';accountAvatarVersion++;
   keys.clear();for(const [provider,key] of priorKeys)keys.set(provider,key);
   StarStore.setGuestMode(true);StarStore.saveKeys(keys);accountDisplay();refreshAccountConnection();
  }
  if(dialog.open)$('accountError').textContent=errorText(error.message);else showError(error.message);
 }finally{
  accountSigningIn=false;cloudHydrating=Boolean(current?.hydrating);
  $('accountPassword').value='';setAccountPhase('');updateConnection();
 }
};
function accountLogoutError(error){return error.code==='INSUFFICIENT_STORAGE'?t('服务器存储空间不足，未能退出登录；当前账户仍保持登录，请稍后重试。'):error.message;}
$('accountSettings').oncancel=event=>{if(accountSigningOut)event.preventDefault();};
$('accountLogout').onclick=async()=>{
 if(accountSigningOut||accountSigningIn||!accountEmail)return;
 accountSigningOut=true;$('settingsStatus').textContent='';setAccountPhase('save');
 try{
  await saveCloudChats();
  setAccountPhase('logout');await accountRequest({action:'logout'});
  cloudReady=false;cloudFailed=false;accountEmail='';accountDisplayName='';accountKeyRing=[];reauthEmail='';accountAvatarData='';accountAvatarVersion++;
  keys.clear();StarStore.setGuestMode(true);StarStore.saveKeys(keys);
  accountDisplay();
  const guest=StarStore.loadHistory();chats=guest?.chats||[];current=undefined;
  if(chats.length)activateChat(chats.find(chat=>chat.id===guest.currentId)||chats[0]);else newChat();
  refreshAccountConnection();$('accountSettings').close();
  if(typeof StarSessionIdle!=='undefined'){StarSessionIdle.sync();StarSessionIdle.notice('已退出登录');StarSessionIdle.changed();}
 }catch(error){
  if($('accountSettings').open)$('settingsStatus').textContent=errorText(accountLogoutError(error));else showError(accountLogoutError(error));
 }finally{
  accountSigningOut=false;setAccountPhase('');
  if(!accountEmail)$('accountButton').focus({preventScroll:true});
 }
};

async function prepareAccountAvatar(file){
 if(file.size>10*1024*1024||!['image/jpeg','image/png','image/webp'].includes(file.type))throw Error(t('请选择不超过 10 MB 的 JPEG、PNG 或 WebP 图片。'));
 const bitmap=await createImageBitmap(file);
 try{
  const canvas=document.createElement('canvas');canvas.width=canvas.height=128;
  const context=canvas.getContext('2d'),side=Math.min(bitmap.width,bitmap.height);
  if(!context||!side)throw Error(t('无法读取这张头像，请选择其他图片。'));
  context.fillStyle='#fff';context.fillRect(0,0,128,128);
  context.drawImage(bitmap,(bitmap.width-side)/2,(bitmap.height-side)/2,side,side,0,0,128,128);
  for(const quality of [.88,.76,.64,.52,.4]){
   const data=canvas.toDataURL('image/jpeg',quality);
   if(data.startsWith('data:image/jpeg;base64,')&&data.length<=12*1024)return data.split(',')[1];
  }
  throw Error(t('无法读取这张头像，请选择其他图片。'));
 }finally{bitmap.close();}
}
async function changeAccountAvatar(file){
 if(!accountEmail||accountAvatarSaving)return;
 const owner=accountEmail,epoch=accountIdentityRevision;
 const isCurrent=()=>accountEmail===owner&&accountIdentityRevision===epoch;
 const status=$('accountAvatarStatus'),upload=$('chooseAccountAvatar'),reset=$('resetAccountAvatar');
 accountAvatarSaving=true;upload.disabled=true;reset.disabled=true;status.textContent=t('正在保存头像…');
 try{
  const avatar=file?await prepareAccountAvatar(file):null;
  if(!isCurrent())return;
  await accountRequest({action:'setAvatar',avatar});
  if(!isCurrent())return;
  accountAvatarData=avatar||'';accountAvatarVersion++;renderAccountAvatars();status.textContent=t('头像已更新。');
 }catch(error){
  if(isCurrent())status.textContent=error.status===429&&error.operationState==='NOT_STARTED'
   ?t('暂时无法保存头像，请再试一次。'):errorText(error.message);
 }
 finally{accountAvatarSaving=false;upload.disabled=false;reset.disabled=false;}
}
function openPersonalization(){
 if(accountSigningIn||accountSigningOut)return;
 setAccountMenu(false);
 $('workspaceActions').open=false;
 if(reauthEmail){requestReauthentication(reauthEmail);return;}
 $('personalizationProfile').hidden=!accountEmail;
 $('accountAvatarStatus').textContent=accountAvatarSaving?t('正在保存头像…'):'';
 $('personalizationDialog').showModal();document.dispatchEvent(new CustomEvent('murmwick:personalization-opening'));
}
$('openPersonalization').onclick=openPersonalization;
$('openGuestPersonalization').onclick=openPersonalization;
$('closePersonalization').onclick=()=>$('personalizationDialog').close();
$('personalizationDialog').onclose=()=>{(accountEmail?$('accountButton'):$('workspaceActions').querySelector('summary')).focus({preventScroll:true});};
$('chooseAccountAvatar').onclick=()=>$('accountAvatarFile').click();
$('accountAvatarFile').onchange=event=>{const file=event.currentTarget.files[0];event.currentTarget.value='';if(file)void changeAccountAvatar(file);};
$('resetAccountAvatar').onclick=()=>changeAccountAvatar(null);
$('openAccountSettings').onclick=()=>{setAccountMenu(false);openAccountSettings();};
$('accountSaveKey').onclick=()=>{const key=$('setupKey').value;$('setupDialog').close();openAccountSettings(true);$('accountKey').value=key;};
function openAccountSettings(showKeys=false){
 $('keyVault').open=showKeys;
 const name=localizedAccountName(accountDisplayName);$('accountProfile').textContent=name?`${name} · ${accountEmail}`:accountEmail;$('settingsStatus').textContent='';
 $('accountProvider').replaceChildren(...providers.map(p=>new Option(p.name,p.id)));$('accountProvider').value=$('provider').value;
 $('accountKey').value='';$('keyLabelInput').value='';renderKeyRing();document.dispatchEvent(new CustomEvent('murmwick:account-settings-opening'));$('accountSettings').showModal();$('accountSettings').scrollTop=0;
}
function renderKeyRing(){const list=$('accountKeyList');list.replaceChildren();const provider=$('accountProvider').value;
 for(const item of accountKeyRing.filter(k=>k.provider===provider)){const row=document.createElement('div');row.className='keyring-row';const name=document.createElement('span');name.textContent=(item.label==='Default'?t('默认密钥'):item.label)+(item.selected?t('（当前使用）'):'');row.append(name);
  if(!item.selected){const use=document.createElement('button');use.type='button';use.textContent=t('选择');use.onclick=()=>keyringAction('selectKey',provider,item.id);row.append(use);}
  const remove=document.createElement('button');remove.type='button';remove.textContent=t('删除');remove.onclick=()=>{if(confirm(t('确认删除此密钥？')))keyringAction('deleteKey',provider,item.id);};row.append(remove);list.append(row);
 }
 if(!list.childElementCount)list.textContent=t('此厂商尚未保存密钥。');
}
async function keyringAction(action,provider,id){try{await accountRequest({action,provider,id});await restoreAccount();if($('provider').value===provider){$('apiKey').value=keys.get(provider)||'';updateConnection();}renderKeyRing();$('settingsStatus').textContent=t('已更新密钥仓。');}catch(error){$('settingsStatus').textContent=errorText(error.message);}}
$('accountProvider').onchange=renderKeyRing;
$('closeAccountSettings').onclick=()=>{document.dispatchEvent(new CustomEvent('murmwick:account-settings-closing'));$('accountSettings').close();};
$('accountSettings').onclose=()=>{
 $('passwordForm').reset();
 $('keyForm').reset();
 $('passwordSettings').open=false;
 $('keyVault').open=false;
 if(accountEmail&&!accountSigningOut)$('accountButton').focus({preventScroll:true});
};
$('passwordForm').onsubmit=async e=>{e.preventDefault();try{await accountRequest({action:'changePassword',currentPassword:$('oldPassword').value,newPassword:$('newPassword').value});$('oldPassword').value='';$('newPassword').value='';$('settingsStatus').textContent=t('密码已更新。');}catch(error){$('settingsStatus').textContent=error.message;}};
$('keyForm').onsubmit=async e=>{e.preventDefault();try{const provider=$('accountProvider').value,key=$('accountKey').value.trim(),label=$('keyLabelInput').value.trim();await accountRequest({action:'addKey',provider,key,label});$('accountKey').value='';$('keyLabelInput').value='';await restoreAccount();if($('provider').value===provider){$('apiKey').value=keys.get(provider)||'';updateConnection();}renderKeyRing();$('settingsStatus').textContent=t('已保存并选择密钥。');}catch(error){$('settingsStatus').textContent=errorText(error.message);}};

document.addEventListener("murmwick:languagechanged",()=>{accountDisplay();setAccountPhase(accountPhase);if($("accountSettings").open)renderKeyRing();if($("libraryDialog").open)refreshFiles();});
