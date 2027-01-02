/** Experimental APK download. Only fixed public assets are permitted. */
const assets = {
  arm64: 'JungleMan-arm64.apk',
  armv7: 'JungleMan-armv7.apk',
  universal: 'JungleMan-universal.apk',
};
const base = 'https://github.com/biigprojject/myvpn/releases/download/v5.5.0-preview.1/';

async function serve(request) {
  const abi = new URL(request.url).searchParams.get('abi') || 'arm64';
  if (!Object.hasOwn(assets, abi)) return new Response('Unknown architecture', { status: 400 });
  const headers = new Headers({ 'Accept-Encoding': 'identity' });
  for (const key of ['range', 'if-range', 'if-none-match', 'if-modified-since']) {
    const value = request.headers.get(key);
    if (value) headers.set(key, value);
  }
  try {
    const upstream = await fetch(base + assets[abi], { method: request.method, headers, redirect: 'follow' });
    if (![200, 206, 304, 416].includes(upstream.status)) {
      return new Response('Experimental APK temporarily unavailable', { status: 503 });
    }
    const out = new Headers({
      'Content-Type': 'application/vnd.android.package-archive',
      'Content-Disposition': `attachment; filename="${assets[abi]}"`,
      'Cache-Control': 'no-transform, no-store',
      'X-Content-Type-Options': 'nosniff',
    });
    for (const key of ['content-length', 'content-range', 'accept-ranges', 'etag', 'last-modified']) {
      const value = upstream.headers.get(key);
      if (value) out.set(key, value);
    }
    const body = request.method === 'HEAD' || upstream.status === 304 ? null : upstream.body;
    return new Response(body, { status: upstream.status, headers: out });
  } catch (_) {
    return new Response('Experimental APK temporarily unavailable', { status: 503 });
  }
}

export function onRequestGet({ request }) { return serve(request); }
export function onRequestHead({ request }) { return serve(request); }
