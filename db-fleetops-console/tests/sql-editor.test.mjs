import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'vite';
import { createSSRApp, h } from 'vue';
import { renderToString } from 'vue/server-renderer';

const root = new URL('..', import.meta.url).pathname;
test('SQL Editor selection, identifier quoting, result rendering and one-shot execution', async t => {
  const server = await createServer({root,server:{middlewareMode:true,hmr:false,ws:false},appType:'custom'});
  try {
    const text = await server.ssrLoadModule('/src/features/sql-editor/sqlText.ts');
    await t.test('executes only selection and quotes table identifiers', () => {
      assert.equal(text.executionText('SELECT 1; SELECT 2;',10,19),'SELECT 2;');
      assert.equal(text.executionText(' SELECT 1; ',0,0),'SELECT 1;');
      assert.equal(text.columnsSql('db`name','table`name'),'SHOW FULL COLUMNS FROM `table``name` FROM `db``name`');
    });
    const {default:Result} = await server.ssrLoadModule('/src/features/sql-editor/SqlResult.vue');
    await t.test('preserves decimal strings, NULL and empty values', async () => {
      const html=await renderToString(createSSRApp({render:()=>h(Result,{execution:{state:'SUCCEEDED',result:{columns:[{name:'amount',type:'DECIMAL'}],rows:[['9007199254740993.01'],[null],['']],truncated:true,elapsedMillis:5}}})}));
      assert.match(html,/9007199254740993.01/); assert.match(html,/NULL/); assert.match(html,/결과 제한/); assert.match(html,/조회 3행/);
    });
    await t.test('shows SQL error and unknown commit separately', async () => {
      const html=await renderToString(createSSRApp({render:()=>h(Result,{execution:{state:'REQUIRES_INSPECTION',result:{errorCode:'2013',errorMessage:'Lost connection',haCompatible:false}}})}));
      assert.match(html,/결과 미확정/); assert.match(html,/커밋 여부/); assert.match(html,/2013/); assert.match(html,/자동 전환 전 권한 확인/);
    });
    await t.test('API serializes the displayed instance and UUID as required preconditions', async()=>{
      const {http}=await server.ssrLoadModule('/src/api/http.ts');
      const {sqlEditorApi}=await server.ssrLoadModule('/src/features/sql-editor/api.ts');
      const originalPost=http.post; let body;
      http.post=async(url,data)=>{body=data;return {data:{id:data.requestId}};};
      try {
        await sqlEditorApi.execute('request',8,'SELECT 1','shown-instance','shown-uuid');
        assert.deepEqual(body,{requestId:'request',databaseId:8,sql:'SELECT 1',expectedInstanceId:'shown-instance',expectedServerUuid:'shown-uuid'});
      } finally {http.post=originalPost;}
    });
    const {useSqlEditor}=await server.ssrLoadModule('/src/features/sql-editor/useSqlEditor.ts');
    const target={databaseId:8,name:'app',databaseName:'app',role:'Primary',instanceId:'instance-source',serverUuid:'source'};
    function controller(api) {
      let controller;
      const app=createSSRApp({setup(){controller=useSqlEditor(8,api);return()=>h('div');}});
      return renderToString(app).then(()=>controller);
    }
    await t.test('posts once, polls after lost response and rejects a concurrent click', async () => {
      let calls=0; let release;
      const first=new Promise(resolve=>release=resolve);
      const ctl=await controller({targets:async()=>[target],execute:async()=>{calls++;await first;throw new Error('lost response');},get:async id=>({id,state:'SUCCEEDED',runtimeStopped:true,result:{rows:[]}})});
      await ctl.unlock('key'); const pending=ctl.run('SELECT 1');
      await ctl.run('SELECT 2'); await ctl.recheck(); assert.equal(calls,1);
      release(); await pending;
      assert.equal(calls,1); assert.equal(ctl.busy.value,false); assert.equal(ctl.executionSql.value,'SELECT 1');
    });
    await t.test('recheck cannot start another GET while an execution poll is pending', async()=>{
      let gets=0; let resolveGet;
      const waiting=new Promise(resolve=>resolveGet=resolve);
      const ctl=await controller({targets:async()=>[target],execute:async()=>({runtimeStopped:false}),get:async()=>{gets++;return waiting;}});
      await ctl.unlock('key'); const pending=ctl.run('SELECT 1');
      while(gets===0) await new Promise(resolve=>setTimeout(resolve,1));
      await ctl.recheck(); await ctl.recheck();
      assert.equal(gets,1); assert.equal(ctl.busy.value,true); assert.equal(ctl.history.value.length,0);
      resolveGet({state:'SUCCEEDED',runtimeStopped:true,result:{rows:[]}}); await pending;
      assert.equal(gets,1); assert.equal(ctl.busy.value,false); assert.equal(ctl.history.value.length,1);
    });
    await t.test('never substitutes another DB for an unavailable requested target', async()=>{
      const ctl=await controller({targets:async()=>[{...target,databaseId:9}]});
      await ctl.unlock('key');
      assert.equal(ctl.databaseId.value,undefined); assert.equal(ctl.target.value,undefined);
      assert.match(ctl.error.value,/직접 선택/);
    });
    await t.test('recheck completes metadata without resending the SQL', async()=>{
      const originalNow=Date.now; let times=[0,1,70000]; let posts=0; let finished=false;
      Date.now=()=>times.shift() ?? 70000;
      try {
        const ctl=await controller({targets:async()=>[target],execute:async()=>{posts++;return {runtimeStopped:false};},get:async()=>finished
          ? {state:'SUCCEEDED',runtimeStopped:true,result:{rows:[['orders']]}}
          : {state:'REQUIRES_INSPECTION',runtimeStopped:false,result:{}}});
        await ctl.unlock('key'); await ctl.inspectTables();
        assert.equal(ctl.busy.value,true); finished=true; times=[100000,100001];
        await ctl.recheck(); assert.deepEqual(ctl.tables.value,['orders']); assert.equal(ctl.busy.value,false); assert.equal(posts,1);
      } finally { Date.now=originalNow; }
    });
    await t.test('sends the displayed physical target and requires explicit refresh and selection after conflict', async()=>{
      let reads=0; let posts=[]; let gets=0;
      const next={...target,instanceId:'instance-next',serverUuid:'next'};
      const ctl=await controller({targets:async()=>++reads===1?[target]:[next],
        execute:async(...args)=>{posts.push(args);throw {response:{status:409,data:{message:'대상 변경'}}};},
        get:async()=>{gets++;}});
      await ctl.unlock('key'); await ctl.run('SELECT 1');
      assert.deepEqual(posts[0].slice(1),[8,'SELECT 1','instance-source','source']);
      assert.equal(reads,1); assert.equal(gets,0); assert.equal(ctl.busy.value,false);
      assert.equal(ctl.target.value.serverUuid,'source');
      ctl.tables.value=['old']; ctl.columns.value=[['old']]; ctl.execution.value={state:'SUCCEEDED'};
      await ctl.refreshTargets();
      assert.deepEqual(ctl.tables.value,[]); assert.deepEqual(ctl.columns.value,[]);
      assert.equal(ctl.execution.value,null); assert.equal(ctl.executionTarget.value,null);
      assert.equal(ctl.target.value,undefined); assert.equal(ctl.targets.value[0].serverUuid,'next');
      await ctl.run('SELECT 1'); assert.equal(posts.length,1);
      ctl.selectTarget(8); await ctl.run('SELECT 1');
      assert.deepEqual(posts[1].slice(1),[8,'SELECT 1','instance-next','next']);
    });
    await t.test('refresh is blocked while busy and execution is blocked while refreshing', async()=>{
      let reads=0; let posts=0; let releaseRun; let releaseRefresh;
      const runWait=new Promise(resolve=>releaseRun=resolve);
      const refreshWait=new Promise(resolve=>releaseRefresh=resolve);
      const ctl=await controller({targets:async()=>{reads++;return reads===1?[target]:refreshWait;},
        execute:async()=>{posts++;await runWait;return {state:'SUCCEEDED',runtimeStopped:true,result:{}};}});
      await ctl.unlock('key'); const running=ctl.run('SELECT 1');
      await ctl.refreshTargets(); assert.equal(reads,1);
      releaseRun(); await running;
      const refreshing=ctl.refreshTargets(); await ctl.run('SELECT 2');
      assert.equal(posts,1); assert.equal(ctl.refreshing.value,true);
      releaseRefresh([target]); await refreshing;
      assert.equal(ctl.refreshing.value,false); assert.equal(ctl.target.value,undefined);
    });
    await t.test('target switch clears previous results and metadata', async()=>{
      const ctl=await controller({targets:async()=>[target,{...target,databaseId:9}],execute:async()=>({state:'SUCCEEDED',runtimeStopped:true,result:{}})});
      await ctl.unlock('key'); await ctl.run('SELECT 1'); ctl.tables.value=['old']; ctl.selectTarget(9);
      assert.equal(ctl.execution.value,null); assert.deepEqual(ctl.tables.value,[]); assert.equal(ctl.databaseId.value,9);
    });
  } finally {await server.close();}
});
