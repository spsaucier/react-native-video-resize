const { parentPort, workerData } = require('node:worker_threads');
const { jsPipeline } = require('./pipeline.js');

jsPipeline(workerData.clip, workerData.out, (frames) => parentPort.postMessage({ frames }))
  .then((result) => parentPort.postMessage({ result }));
