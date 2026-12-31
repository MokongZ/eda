"use strict";
const fs=require("fs"),vm=require("vm"),assert=require("assert");
const ids=["token","login","logout","source","scope","target","choices","profiles","enroll","refresh","routes","key","metadata","newKey","accept","byKey","pending","capacity","runId","seq","status","lineage","execute","reconcile","cancel","abort","draft","mappingDraft","previewMapping","publishMapping","result"];
const elements=Object.fromEntries(ids.map(id=>[id,{value:"",textContent:"",children:[],listeners:{},
 addEventListener(event,fn){this.listeners[event]=fn;},replaceChildren(...nodes){this.children=nodes;this.value="";},add(node){this.children.push(node);}}]));
const routeA={source:"a",scope:"inventory",target:"t1",mode:"BATCH",mappingVersion:"version-a"}, routeB={source:"b",scope:"inventory",target:"t2",mode:"API",mappingVersion:"version-b"};
const calls=[];let nextFailure=false;
const ctx={AbortController,document:{getElementById:id=>elements[id]},Option:function(text,value){this.text=text;this.value=value;},
 URLSearchParams,crypto:{randomUUID:()=>"request-key-mock-"+String(calls.length).padStart(8,"0")},confirm:()=>true,
 fetch:async (url,params)=>{calls.push({url,params});if(nextFailure){nextFailure=false;return {ok:false,status:401};}
 let data={runId:"r1",sequence:1,state:"FROZEN"};
 if(url.includes("registry/routes"))data=[routeA,routeB];
 else if(url.includes("metadata?"))data={shapes:[{shape:{subject:"RESOURCE",container:"store",resourceType:"Item"},fields:[{name:"name",observedTypes:["STRING"],missing:0,explicitNull:0}]}]};
 else if(url.includes("mapping/preview"))data={previewToken:"opaque-preview-token",evidence:{mappingVersion:"new-map"}};
 else if(url.includes("mapping/publish"))data={mappingVersion:"new-map"};
 return {ok:true,json:async()=>data};}};
vm.runInNewContext(fs.readFileSync(process.argv[2],"utf8"),ctx);
let checks=0;
function check(v){checks++;assert(v);}
async function click(id){await elements[id].listeners.click();}
(async()=>{
  elements.token.value="secretA";await click("login");
  check(calls[0].params.headers.Authorization==="Bearer secretA");
  check(elements.token.value==="");check(elements.routes.children.length===3);
  elements.routes.value="0";await click("newKey");await click("accept");
  check(elements.runId.value==="r1");check(calls.at(-1).url.includes("source=a"));
  await click("newKey");check(elements.runId.value==="");
  nextFailure=true;await click("accept");
  const failedCount=calls.length;await click("execute");check(calls.length===failedCount);
  await click("byKey");elements.key.listeners.input();check(elements.runId.value==="");
  const key=elements.key.value;const count=calls.length;
  elements.routes.value="1";elements.routes.listeners.change();await click("accept");await click("byKey");
  check(calls.length===count);check(elements.key.value===key);check(elements.runId.value==="");
  elements.routes.value="0";elements.routes.listeners.change();await click("byKey");
  check(calls.at(-1).params.headers["Idempotency-Key"]===key);
  nextFailure=true;elements.token.value="wrong";await click("login");
  check(elements.routes.children.length===1);check(elements.key.value===""&&elements.runId.value==="");
  check(!elements.result.textContent.includes("secretA"));
  const before=calls.length;await click("refresh");check(calls.length===before);
  elements.token.value="secretB";await click("login");check(calls.at(-1).params.headers.Authorization==="Bearer secretB");
  elements.routes.value="0";await click("metadata");await click("draft");
  check(JSON.parse(elements.mappingDraft.value).mappings[0].rules[0].operation==="COPY");
  let countBefore=calls.length;await click("publishMapping");check(calls.length===countBefore);
  await click("previewMapping");check(calls.at(-1).params.headers["Content-Type"]==="application/json");
  check(!elements.result.textContent.includes("opaque-preview-token"));
  elements.mappingDraft.listeners.input();countBefore=calls.length;await click("publishMapping");check(calls.length===countBefore);
  await click("previewMapping");await click("publishMapping");
  const publish=calls.find(c=>c.url.includes("mapping/publish"));
  check(publish.params.headers["X-Preview-Token"]==="opaque-preview-token"&&!publish.url.includes("opaque-preview-token")&&!publish.params.body.includes("opaque-preview-token"));
  await click("logout");check(elements.routes.children.length===1&&elements.key.value==="");
  check(calls.every(c=>c.params.credentials==="omit"&&c.params.redirect==="error"));
  elements.token.value="third";await click("login");
  let complete;
  ctx.fetch=()=>new Promise(resolve=>{complete=resolve;});
  const loading=click("refresh");await click("logout");
  complete({ok:true,json:async()=>[routeA]});await loading;
  check(elements.routes.children.length===1);
  check(elements.result.textContent.includes("令牌已清除"));
  console.log("P7 client mock-state checks="+checks);
})().catch(e=>{console.error(e);process.exitCode=1;});
