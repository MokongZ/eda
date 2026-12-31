"use strict";
(() => {
  let token="", choices=[], routes=[], busy=false, exact=null, keyRoute=null, metadataState=null, mappingPreview=null;
  let session = new AbortController();
  function clearRun(){
    exact=null;
    $("runId").value="";
    $("seq").value="";
  }
  function invalidateSession(){
    session.abort();
    session=new AbortController();
    busy=false;
    clearSession();
    $("token").value="";
  }
  const $=id=>document.getElementById(id), val=id=>$(id).value.trim(), api="api/platform/v2/";
  const output=value=>{$("result").textContent=typeof value==="string"?value:JSON.stringify(value,null,2);};
  const select=(id,items,label)=>{const elt=$(id);elt.replaceChildren(new Option("请选择",""));items.forEach((item,i)=>elt.add(new Option(label(item),String(i))));};
  const pick=(id,items)=>{const index=val(id);if(index===""||!items[Number(index)])throw Error("请选择");return items[Number(index)];};
  const query=obj=>new URLSearchParams(obj).toString();
  const logical=()=>({source:val("source"),scope:val("scope"),target:val("target")});
  const route=()=>{const r=pick("routes",routes);return {source:r.source,scope:r.scope,target:r.target,mode:r.mode};};
  const routeKey=r=>query(r);
  async function call(path,method,params={},key=null,body=null,preview=null){
    if(!token)throw Error("请先输入授权令牌");
    const headers={Authorization:"Bearer "+token};if(key)headers["Idempotency-Key"]=key;
    if(body!==null)headers["Content-Type"]="application/json";if(preview!==null)headers["X-Preview-Token"]=preview;
    const signal=session.signal;
    const options={method,headers,signal,credentials:"omit",redirect:"error",cache:"no-store"};
    if(body!==null)options.body=body;
    const res=await fetch(api+path+"?"+query(params),options);
    if(!res.ok)throw Error("请求未确认 / HTTP "+res.status+"。请使用原键或原 run ID 查询，不要盲目重试新任务。");
    const data=await res.json();
    signal.throwIfAborted();
    return data;
  }
  function showRun(r,selected){
    if(routeKey(selected)!==routeKey(route()))return;
    exact=r.runId&&r.sequence?{route:routeKey(selected),runId:r.runId,sequence:String(r.sequence)}:null;
    $("runId").value=exact?.runId??"";$("seq").value=exact?.sequence??"";output(r);
  }
  function requireExact(r){if(!exact||exact.route!==routeKey(r))throw Error("请选择原路由并查询确切 run");return {runId:exact.runId,sequence:exact.sequence};}
  function connect(id,fn){
    $(id).addEventListener("click",async()=>{
      if(busy)return;
      const active=session;
      busy=true;
      $("key").disabled=true;
      $("routes").disabled=true;
      try{await fn();}
      catch(e){if(session===active)output(e.message);}
      finally{
        if(session===active){
          busy=false;
          $("key").disabled=false;
          $("routes").disabled=false;
        }
      }
    });
  }
  async function refresh(){
    routes=await call("registry/routes","GET");select("routes",routes,r=>r.source+" / "+r.scope+" → "+r.target);
    exact=null;$("runId").value="";$("seq").value="";output(routes);
  }
  function clearSession(){token="";choices=[];routes=[];exact=null;keyRoute=null;metadataState=null;mappingPreview=null;$("mappingDraft").value="";$("key").value="";$("runId").value="";$("seq").value="";
    $("source").value="";$("scope").value="";$("target").value="";select("profiles",[],()=>{});select("routes",[],()=>{});output("令牌已清除。");}
  connect("login",async()=>{const entered=val("token");$("token").value="";clearSession();token=entered;const current=session;try{await refresh();}catch(e){if(session===current)clearSession();throw e;}});
  $("logout").addEventListener("click",()=>{
    invalidateSession();
    $("key").disabled=false;
    $("routes").disabled=false;
  });
  $("key").addEventListener("input",clearRun);
  connect("choices",async()=>{choices=await call("registry/choices","GET",logical());select("profiles",choices,c=>c.sourceProfile+" ("+c.sourceKind+") → "+c.targetProfile+" ("+c.targetKind+")");output(choices);});
  connect("enroll",async()=>{const c=pick("profiles",choices);output(await call("registry/routes","POST",{...logical(),sourceProfile:c.sourceProfile,targetProfile:c.targetProfile}));await refresh();});
  connect("refresh",refresh);
  connect("capacity",async()=>{
    const usage=await call("capacity","GET",route());
    output({status:usage.warning?"容量预警，请检查保留策略与磁盘空间":"容量正常",...usage});
  });
  connect("metadata",async()=>{
    const r=route(),data=await call("metadata","POST",r);metadataState={route:routeKey(r),data};mappingPreview=null;output(data);
  });
  connect("draft",()=>{
    const r=route();if(!metadataState||metadataState.route!==routeKey(r))throw Error("请先发现当前路由元数据");
    const entities=[],mappings=[];
    for(const group of metadataState.data.shapes){
      const fields=[],rules=[];
      for(const f of group.fields){
        const types=f.observedTypes.filter(t=>t!=="NULL");
        if(types.length>1)throw Error("存在混合类型，请显式定义该字段的批准模型");
        const type=types[0]??"NULL",required=f.missing===0,nullable=f.explicitNull>0||type==="NULL";
        fields.push({name:f.name,type,required,nullable});
        rules.push({targetField:f.name,sourceField:f.name,operation:"COPY",onMissing:required?"ERROR":"OMIT",onNull:nullable?"NULL":"ERROR"});
      }
      entities.push({shape:group.shape,fields});mappings.push({shape:group.shape,rules});
    }
    if(!entities.length)throw Error("空观测不能自动推断完整模型，请显式定义");
    $("mappingDraft").value=JSON.stringify({source:{modelId:"source-model",entities},target:{modelId:"target-model",entities},mappings},null,2);
    mappingPreview=null;output("已生成待人工确认的同名字段草案。");
  });
  $("mappingDraft").addEventListener("input",()=>{mappingPreview=null;});
  connect("previewMapping",async()=>{
    const r=route(),selected=pick("routes",routes),body=val("mappingDraft");
    if(!body)throw Error("请输入映射草案配置");JSON.parse(body);
    const answer=await call("mapping/preview","POST",{...r,current:selected.mappingVersion},null,body);
    mappingPreview={route:routeKey(r),version:selected.mappingVersion,body,token:answer.previewToken};
    output(answer.evidence);
  });
  connect("publishMapping",async()=>{
    const r=route(),selected=pick("routes",routes),body=val("mappingDraft");
    if(!mappingPreview||mappingPreview.route!==routeKey(r)||mappingPreview.version!==selected.mappingVersion||mappingPreview.body!==body)
      throw Error("需要当前草案和当前路由版本的有效预览");
    if(!confirm("发布为新映射版本？已冻结历史计划不会改写。"))return;
    const response=await call("mapping/publish","POST",{...r,current:selected.mappingVersion},null,body,mappingPreview.token);
    mappingPreview=null;await refresh();output(response);
  });
  $("routes").addEventListener("change",()=>{exact=null;mappingPreview=null;metadataState=null;$("mappingDraft").value="";$("runId").value="";$("seq").value="";
    if(keyRoute&&val("key"))output("原幂等键仍绑定先前路由。切回原路由核对，或明确生成新的幂等键。");});
  connect("newKey",()=>{if(!crypto.randomUUID)throw Error("需要安全上下文");
    if(val("key")&&!confirm("替换原幂等键？尚未确认的请求应先用原键查询。"))return;
    clearRun();
    $("key").value=crypto.randomUUID();keyRoute=routeKey(route());});
  connect("accept",async()=>{clearRun();const r=route(),k=val("key");if(!k)throw Error("需要幂等键");if(keyRoute&&keyRoute!==routeKey(r))throw Error("幂等键已绑定不同路由");keyRoute=routeKey(r);showRun(await call("requests","POST",r,k),r);});
  connect("byKey",async()=>{clearRun();const r=route(),k=val("key");if(!k)throw Error("需要原幂等键");
    if(keyRoute&&keyRoute!==routeKey(r))throw Error("原幂等键绑定不同路由");keyRoute=routeKey(r);showRun(await call("requests/by-key","GET",r,k),r);});
  connect("pending",async()=>{clearRun();const r=route(),items=await call("requests/pending","GET",r);if(items.length===1)showRun(items[0],r);else{exact=null;$("runId").value="";$("seq").value="";output(items);}});
  connect("status",async()=>{const r=route(),e=requireExact(r);showRun(await call("requests/"+encodeURIComponent(e.runId),"GET",{...r,sequence:e.sequence}),r);});
  connect("lineage",async()=>{const r=route(),e=requireExact(r);output(await call("requests/"+encodeURIComponent(e.runId)+"/lineage","GET",{...r,sequence:e.sequence}));});
  for(const [id,op] of [["execute","EXECUTE"],["reconcile","RECONCILE"],["abort","ABORT"]]){
    connect(id,async()=>{const r=route(),e=requireExact(r);if(op==="ABORT"&&!confirm("中止选中的确切冻结计划？"))return;showRun(await call("requests/"+encodeURIComponent(e.runId)+"/resume","POST",{...r,sequence:e.sequence,operation:op}),r);});
  }
  connect("cancel",async()=>{const r=route(),e=requireExact(r);if(!confirm("取消选中的未冻结预约？"))return;showRun(await call("requests/"+encodeURIComponent(e.runId)+"/cancel-reservation","POST",{...r,sequence:e.sequence}),r);});
})();
