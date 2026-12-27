/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

// The loop of update_build_status.yml, which watches the Build checks and the matrix verdicts
// in one job, and the job that dispatches its next run. The scripts are read from the workflow
// and run with a fake clock: the sync pass, the checker's child process and GitHub are stubs.
//
// Run with: node --test .github/workflows/update_build_status/varka_watch.test.js

'use strict'

const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('fs')
const path = require('path')

const workflow = fs.readFileSync(path.join(__dirname, '..', 'update_build_status.yml'), 'utf8')
const AsyncFunction = Object.getPrototypeOf(async () => {}).constructor

// The text of a job, from its key to the next job's.
function job(name) {
  const from = workflow.indexOf('\n  ' + name + ':\n')
  if (from < 0) {
    return ''
  }
  const rest = workflow.slice(from + 1)
  const next = rest.slice(1).search(/\n {2}[a-z]+:\n/)
  return next < 0 ? rest : rest.slice(0, next + 1)
}

// The `script: |` block of a job.
function scriptOf(name) {
  const lines = job(name).split('\n')
  const at = lines.findIndex(line => line.trim() == 'script: |')
  assert.ok(at >= 0, 'the job ' + name + ' has no script')
  const indent = lines[at].indexOf('script') + 2
  const body = []
  for (const line of lines.slice(at + 1)) {
    if (line.trim() && line.search(/\S/) < indent) {
      break
    }
    body.push(line.slice(indent))
  }
  return body.join('\n')
}

const context = {
  repo: {owner: 'vecbricks', repo: 'varka'},
  payload: {repository: {default_branch: 'master'}},
  runId: 1
}

// Runs the watch. `sync(minute)` is {inFlight, heads} or throws; `child(minute, minutes, n)` is
// [minutes it runs, its exit code] of the n-th checker, started with `--watch minutes`.
// `setup` is the minutes from the job's start to the script's.
async function watch({sync = () => ({inFlight: 0}), child = () => [1, 0], setup = 0}) {
  const minute = 60000
  const jobStart = 1000000 * minute
  let now = jobStart + setup * minute
  const since = () => (now - jobStart) / minute
  let ended = false
  const timers = []
  const out = {dispatched: 0, failed: [], spawned: [], passes: [], done: undefined}
  const later = (fn, ms) => {
    const timer = {at: now + ms, fn}
    timers.push(timer)
    return timer
  }
  const cancel = timer => {
    const i = timers.indexOf(timer)
    if (i >= 0) {
      timers.splice(i, 1)
    }
  }
  const spawn = (command, args) => {
    const on = {}
    const [length, code] = child(since(), Number(args[args.length - 1]), out.spawned.length)
    out.spawned.push({at: since(), command, args, code})
    later(() => on.exit(code), length * minute)
    return {
      on: (event, fn) => { on[event] = fn },
      kill: () => { later(() => on.exit(null), 0) }
    }
  }
  // The sync pass is the script's own, over GitHub: a stub stands for it here.
  const source = scriptOf('update').replace('inFlight = await syncPass()',
    'inFlight = await stubPass(heads)')
  assert.ok(source.includes('stubPass'), 'the loop no longer calls syncPass()')
  const stubPass = async heads => {
    out.passes.push(since())
    const said = sync(since())
    for (const head of said.heads || ['a']) {
      heads.add(head)
    }
    return said.inFlight
  }
  const github = {
    hook: {before() {}},
    rest: {actions: {createWorkflowDispatch: async () => { out.dispatched++ }}}
  }
  const core = {
    setFailed: message => out.failed.push(message),
    setOutput: (name, value) => { out[name] = value }
  }
  const run = new AsyncFunction('stubPass', 'github', 'context', 'core', 'require', 'process',
    'setTimeout', 'clearTimeout', 'Date', 'console', source)
  let error
  const env = {JOB_STARTED: String(jobStart / 1000), RUNNER_TEMP: '/runner'}
  run(stubPass, github, context, core, () => ({spawn, execFileSync() {}}), {env}, later, cancel,
    {now: () => now}, {log() {}, error() {}})
    .catch(e => { error = e })
    .finally(() => { ended = true })
  for (;;) {
    for (let i = 0; i < 200; i++) {
      await null
    }
    if (ended) {
      break
    }
    assert.ok(timers.length, 'the loop waits for nothing')
    timers.sort((a, b) => a.at - b.at)
    const timer = timers.shift()
    now = timer.at
    timer.fn()
  }
  if (error) {
    throw error
  }
  out.end = since()
  // A next run is asked for by the script itself, or left to the job after it.
  out.again = out.dispatched > 0 || out.done === false
  return out
}

// Runs the `again` job's script after a watch job of `minutes`; the dispatches it made.
async function again(minutes) {
  let dispatched = 0
  const started = Date.parse('2026-12-27T00:00:00Z')
  const jobs = [{
    name: 'Update build status',
    started_at: new Date(started).toISOString(),
    completed_at: new Date(started + minutes * 60000).toISOString()
  }]
  const github = {rest: {actions: {
    listJobsForWorkflowRun: async () => ({data: {jobs}}),
    createWorkflowDispatch: async () => { dispatched++ }
  }}}
  const run = new AsyncFunction('github', 'context', 'console', scriptOf('again'))
  await run(github, context, {log() {}})
  return dispatched
}

const failing = () => { throw new Error('GitHub is down') }

test('the loop ends when nothing is in flight and no verdict waits', async () => {
  const out = await watch({})
  assert.equal(out.end, 2)
  assert.equal(out.again, false)
})

test('each half keeps the job while it has work', async () => {
  const busy = await watch({sync: t => ({inFlight: t < 30 ? 2 : 0})})
  assert.ok(busy.end >= 30 && busy.spawned.length > 1)
  const waiting = await watch({child: () => [40, 0]})
  assert.equal(waiting.end, 40)
  assert.ok(waiting.passes.length > 10)
})

test('a new head is judged at once', async () => {
  const out = await watch({
    sync: t => ({inFlight: t < 8 ? 1 : 0, heads: t < 4 ? ['a'] : ['a', 'b']})
  })
  assert.deepEqual(out.spawned.map(s => s.at), [0, 4])
})

test('work left at the cap asks for the next run', async () => {
  const busy = await watch({sync: () => ({inFlight: 1})})
  assert.ok(busy.end <= 330 && busy.again)
  const waiting = await watch({child: (t, minutes) => [Math.max(1, minutes - 9), 3]})
  assert.ok(waiting.end <= 330 && waiting.again)
})

test('a waiting verdict is remembered past a checker that could not judge', async () => {
  const out = await watch({
    sync: t => ({inFlight: 0, heads: t < 322 ? ['a'] : ['a', 'b']}),
    child: (t, minutes, n) => n == 0 ? [321, 3] : [0.5, 2]
  })
  assert.ok(out.spawned.some(s => s.code == 2))
  assert.ok(out.again)
})

test('a waiting verdict is tried again after a checker that failed', async () => {
  const out = await watch({child: (t, minutes, n) => n == 0 ? [1, 0] : [1, 2]})
  assert.equal(out.again, false)
  const retried = await watch({
    sync: t => ({inFlight: t < 20 ? 1 : 0}),
    child: (t, minutes, n) => n == 0 ? [1, 3] : n < 4 ? [1, 2] : [1, 0]
  })
  assert.equal(retried.spawned.length, 5)
  assert.equal(retried.again, false)
})

test('a checker that hangs leaves the job time to end', async () => {
  // Ten minutes went by before the script, and the checker would run past every limit.
  const out = await watch({setup: 10, child: (t, minutes) => [minutes + 60, 3]})
  assert.ok(out.end <= 345, 'ended ' + out.end + ' minutes into a job of 355')
  assert.ok(out.again)
})

test('the sync does not wait for the history the checker needs', async () => {
  // The checkout before the script is the sync's small one.
  assert.doesNotMatch(job('update'), /fetch-depth: 0/)
  assert.match(job('update'), /sparse-checkout: \|/)
  // The checker clones for itself, so a clone that fails is its failure alone.
  const out = await watch({sync: t => ({inFlight: t < 20 ? 1 : 0}), child: () => [1, 128]})
  assert.equal(out.spawned[0].command, 'bash')
  assert.match(out.spawned[0].args[1], /git clone/)
  assert.ok(out.passes.length >= 10)
  assert.equal(out.passes[0], 0)
})

test('a sync that keeps failing does not stop the checker, nor chain runs', async () => {
  const alone = await watch({sync: failing})
  assert.equal(alone.end, 8)
  assert.equal(alone.again, false)
  const beside = await watch({sync: failing, child: () => [60, 0]})
  assert.equal(beside.end, 60)
  assert.equal(beside.failed.length, 1)
})

test('only the job that dispatches may start workflows', async () => {
  assert.doesNotMatch(job('update'), /^ +actions: write$/m)
  assert.match(job('again'), /^ +actions: write$/m)
  assert.doesNotMatch(job('again'), /checkout/)
  assert.match(job('again'), /needs: update/)
  assert.match(job('again'), /always\(\)/)
})

test('the next run is dispatched only after a long one', async () => {
  assert.equal(await again(355), 1)
  assert.equal(await again(322), 1)
  // A run that fails at once dispatches nothing, so runs cannot chain without end.
  assert.equal(await again(1), 0)
  assert.equal(await again(40), 0)
})

test('the jobs run in this repository alone', () => {
  for (const name of ['update', 'again']) {
    assert.match(job(name), /github\.repository == 'vecbricks\/varka'/)
  }
})
