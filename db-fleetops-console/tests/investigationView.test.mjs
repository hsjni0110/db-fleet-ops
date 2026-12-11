import { test } from 'node:test';
import assert from 'node:assert/strict';
import { aggregateExecutions, snapshotExecutions, isDiagnosticSql, scanFinding } from '../src/utils/investigationView.ts';
const evidence = rows => ({ rows, status:'OK', sql:'SELECT', parameters:[], question:'', message:'', observedAt:'2026-12-06T06:00:00Z' });
const row = { threadId:7,eventId:3,timerStart:1e12,seconds:2,endEventId:null,sqlText:'UPDATE coupon SET note=1',rowsExamined:0,rowsAffected:0 };
const obs = (id, rows, locks=[]) => ({id,databaseId:2,observedAt:`2026-12-06T06:0${id}:00Z`,evidence:{identity:evidence([{serverUuid:'server',bootAt:'2026-12-06T00:00:00Z'}]),clock:evidence([{timerNow:1e12,wallTime:'2026-12-06T06:00:00Z'}]),current:evidence(rows),locks:evidence(locks)}});
test('range search combines executions and retains earlier blocking evidence with completed stats',()=>{
 const before=obs(1,[row],[{waitingThreadId:7,waitingEventId:4,blockingSessionId:20}]);
 const after=obs(2,[{...row,seconds:20,endEventId:8,rowsAffected:1}]);
 const other=obs(3,[{...row,threadId:8}]);
 const result=aggregateExecutions([other,before,after]);
 assert.equal(result.length,2); assert.equal(result[0].seconds,20); assert.equal(result[0].observedLock,true);
 assert.equal(result[0].samples.find(r=>r.observationId===1).lockRows[0].blockingSessionId,20);
});
test('range excludes stale history but includes executions overlapping the requested interval',()=>{
 const data=obs(1,[row]);
 assert.equal(aggregateExecutions([data],Date.parse('2026-12-06T06:01Z')).length,0);
 assert.equal(aggregateExecutions([data],Date.parse('2026-12-06T06:00:01Z')).length,1);
});
test('reused identifiers with different timer starts are not merged',()=>{
 assert.equal(aggregateExecutions([obs(1,[row]),obs(2,[{...row,timerStart:5e12}])]).length,2);
});
test('duplicate collection sources retain one execution per snapshot',()=>{
 const data=obs(1,[row]);data.evidence.history=evidence([row]);
 assert.equal(snapshotExecutions(data).length,1);
});
test('diagnostic SQL is distinguishable without hiding business UPDATE',()=>{
 for (const sql of ['EXPLAIN UPDATE coupon SET note=1','/* check */ SELECT * FROM performance_schema.threads','SHOW INDEX FROM coupon']) assert.equal(isDiagnosticSql(sql),true);
 assert.equal(isDiagnosticSql('UPDATE coupon SET note=1'),false);
});
test('observed scan stats do not claim index absence without an explain plan',()=>{
 assert.match(scanFinding({...row,rowsExamined:100000,rowsAffected:1}),/의심/);
 assert.match(scanFinding(row,{status:'OK',rows:[{type:'index',key:'PRIMARY',table:'coupon'}]}),/인덱스 전체 스캔/);
 assert.match(scanFinding(row,{status:'OK',rows:[{type:'range',key:'idx_owner'}]}),/인덱스 접근/);
});
test('completed samples retain a known session instead of a later history row with missing mapping',()=>{
 const mapped=obs(1,[{...row,sessionId:106,endEventId:8,seconds:20}]);
 const unmapped=obs(2,[{...row,sessionId:null,endEventId:8,seconds:20}]);
 const result=aggregateExecutions([unmapped,mapped])[0];
 assert.equal(result.sessionId,106);assert.equal(result.observationId,1);
});
test('SELECT rows affected is not misinterpreted as an UPDATE scan ratio',()=>{
 assert.equal(scanFinding({...row,sqlText:'SELECT * FROM coupon',rowsExamined:100000,rowsAffected:0}),'실행계획 분석 전');
});

test('identical timer identifiers from different boots remain separate', () => {
 const before = obs(1, [row]);
 const after = obs(2, [row]);
 after.evidence.identity.rows[0].bootAt = '2026-12-06T05:00:00Z';
 assert.equal(aggregateExecutions([before, after]).length, 2);
});
test('boot estimate jitter across a second boundary retains one execution', () => {
 const before = obs(1, [row]);
 const after = obs(2, [row]);
 before.evidence.identity.rows[0].bootAt = '2026-12-06T00:00:00.900Z';
 after.evidence.identity.rows[0].bootAt = '2026-12-06T00:00:01.100Z';
 const aggregated = aggregateExecutions([before, after]);
 assert.equal(aggregated.length, 1);
 for (const observation of [before, after]) {
  const sample = snapshotExecutions(observation)[0];
  assert.ok(aggregated.find(group => group.samples.some(member => member.identity === sample.identity)));
 }
});
test('missing or invalid boot identity cannot merge unrelated observations', () => {
 for (const field of ['serverUuid', 'bootAt']) {
  const before = obs(1, [row]); const after = obs(2, [row]);
  delete before.evidence.identity.rows[0][field];
  delete after.evidence.identity.rows[0][field];
  assert.equal(aggregateExecutions([before, after]).length, 2);
 }
 const before = obs(1, [row]); const after = obs(2, [row]);
 before.evidence.identity.rows[0].bootAt = 'invalid';
 after.evidence.identity.rows[0].bootAt = 'invalid';
 assert.equal(aggregateExecutions([before, after]).length, 2);
});

test('incomplete execution identifiers remain observation-local', () => {
 for (const field of ['threadId', 'eventId', 'timerStart']) {
  const incomplete = { ...row }; delete incomplete[field];
  assert.equal(aggregateExecutions([obs(1, [incomplete]), obs(2, [incomplete])]).length, 2);
 }
});
