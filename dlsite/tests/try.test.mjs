import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
const src = await fs.readFile(new URL('../functions/try.js', import.meta.url), 'utf8');
const worker = await import(`data:text/javascript;base64,${Buffer.from(src).toString('base64')}`);

test('forwards range and serves upstream 206 without buffering or rewriting', async () => {
  let seen;
  globalThis.fetch = async (url, init) => {
    seen = {url, init};
    return new Response(new Uint8Array([1, 2, 3]), {status:206, headers:{
      'Content-Range':'bytes 7-9/100', 'Content-Length':'3', 'Accept-Ranges':'bytes', 'ETag':'"abc"',
    }});
  };
  const request = new Request('https://preview.example/try?abi=armv7', {headers:{Range:'bytes=7-9', 'If-Range':'"abc"'}});
  const response = await worker.onRequestGet({request});
  assert.equal(seen.init.headers.get('range'), 'bytes=7-9');
  assert.equal(seen.init.headers.get('if-range'), '"abc"');
  assert.ok(seen.url.endsWith('/JungleMan-armv7.apk'));
  assert.equal(response.status,206);
  assert.equal(response.headers.get('content-range'),'bytes 7-9/100');
  assert.deepEqual([...new Uint8Array(await response.arrayBuffer())], [1,2,3]);
});

test('returns 416 and content-range for invalid resume offset', async () => {
  globalThis.fetch = async () => new Response('bad range', {status:416,headers:{'Content-Range':'bytes */100'}});
  const response = await worker.onRequestGet({request:new Request('https://preview.example/try')});
  assert.equal(response.status,416);
  assert.equal(response.headers.get('content-range'),'bytes */100');
});

test('unknown ABI is rejected and unavailable upstream does not redirect', async () => {
  globalThis.fetch = async () => { throw new Error('offline'); };
  assert.equal((await worker.onRequestGet({request:new Request('https://preview.example/try?abi=other')})).status,400);
  const response = await worker.onRequestGet({request:new Request('https://preview.example/try')});
  assert.equal(response.status,503);
  assert.equal(response.headers.get('location'),null);
});

test('HEAD returns metadata without a response body', async () => {
  globalThis.fetch = async (_, init) => {
    assert.equal(init.method,'HEAD');
    return new Response(null, {status:200,headers:{'Content-Length':'100','Accept-Ranges':'bytes'}});
  };
  const response = await worker.onRequestHead({request:new Request('https://preview.example/try', {method:'HEAD'})});
  assert.equal(response.headers.get('content-length'),'100');
  assert.equal(response.body,null);
});

test('explicit 5.5.1 selects the new experimental release', async () => {
  let seen;
  globalThis.fetch = async (url) => { seen = url; return new Response('x', {status:200}); };
  const response = await worker.onRequestGet({request:new Request('https://preview.example/try?version=5.5.1')});
  assert.equal(response.status,200);
  assert.ok(seen.includes('/v5.5.1-preview.1/JungleMan-arm64.apk'));
  assert.equal((await worker.onRequestGet({request:new Request('https://preview.example/try?version=other')})).status,400);
});


test('explicit 5.7.0 selects the DNS tunnel preview without replacing earlier versions', async () => {
  let seen;
  globalThis.fetch = async (url) => { seen = url; return new Response('x', {status:200}); };
  const response = await worker.onRequestGet({request:new Request('https://preview.example/try?version=5.7.0')});
  assert.equal(response.status,200);
  assert.ok(seen.includes('/v5.7.0-preview.1/JungleMan-arm64.apk'));
});
