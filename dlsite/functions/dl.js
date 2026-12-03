/**
 * Jungle VPN — permanent public APK download (Cloudflare Pages Function).
 *
 * Streams the latest GitHub Release asset ("JungleMan.apk") from this
 * Pages project, so the audience only ever sees:
 *
 *     https://<your-pages-subdomain>.pages.dev/dl
 *
 * Nothing github.com / workers.dev is exposed in the URL. Zero storage,
 * zero secrets — the release asset is public.
 */
export async function onRequestGet() {
  const src = 'https://github.com/biigprojject/myvpn/releases/latest/download/JungleMan.apk';
  try {
    const upstream = await fetch(src, { redirect: 'follow' });
    if (!upstream.ok || !upstream.body) throw new Error('upstream HTTP ' + upstream.status);
    return new Response(upstream.body, {
      status: 200,
      headers: {
        'content-type': 'application/vnd.android.package-archive',
        'content-disposition': 'attachment; filename="JungleMan.apk"',
        'cache-control': 'public, max-age=3600',
      },
    });
  } catch (e) {
    return Response.redirect(src, 302);
  }
}
