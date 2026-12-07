#!/usr/bin/env node
// Runs the linked Scala.js dotc (main.js) in a worker thread: the compiler recurses deeply and the
// main thread's stack cannot be enlarged after startup, a worker's can (resourceLimits.stackSizeMb).
//
//   node dotc.js <dotc arguments>
//
// DOTC_MAIN       path to the linked main.js (default: the fastLinkJS output of this sbt build)
// DOTC_STACK_MB   worker stack size in MB (default: 256)
'use strict';
const { Worker, isMainThread } = require('worker_threads');
const path = require('path');

const mainJs = process.env.DOTC_MAIN ||
  path.join(__dirname, '..', 'target', 'scala-3.10.0', 'compiler-fastopt', 'main.js');

if (isMainThread) {
  const stackSizeMb = parseInt(process.env.DOTC_STACK_MB || '256', 10);
  const worker = new Worker(__filename, {
    argv: process.argv.slice(2),
    resourceLimits: { stackSizeMb, maxOldGenerationSizeMb: 4096 },
  });
  worker.on('error', (e) => {
    console.error(e && e.stack || e);
    process.exitCode = 2;
  });
  worker.on('exit', (code) => {
    if (code !== 0) process.exitCode = code;
  });
} else {
  // The worker's stdout/stderr are piped to the parent's; the entry point sets process.exitCode.
  require(mainJs);
}
