# dlsite — Jungle VPN download page (Cloudflare Pages)

Permanent, github-free, workers.dev-free download link:

    https://<your-chosen-name>.pages.dev/
        → branded download page (index.html)
    https://<your-chosen-name>.pages.dev/dl
        → streams the latest APK (functions/dl.js)

Free forever — no domain purchase needed, no secrets, no storage.

## Deploy (2 options)

### A) Wrangler CLI (fastest, ~1 minute)

    npx wrangler pages project create jungleman-dl
    npx wrangler pages deploy dlsite --project-name jungleman-dl

Pick any project name you like — it becomes the subdomain:
`<name>.pages.dev`. No feri63616, no biigprojject, no github.com.

### B) Dashboard, no CLI

1. dash.cloudflare.com → Workers & Pages → Create → Pages → **Connect to Git**
2. Pick the `myvpn` repo → Build command: *(empty)* → Build output dir: `dlsite`
3. Deploy — then share `https://<project>.pages.dev/`

Every future push that changes `dlsite/` auto-deploys a refreshed page.
The `/dl` function always streams the **latest release** asset, so the page
and the file never need manual updating.

## Experimental Android preview

`/try` serves the explicitly published `v5.5.0-preview.1` experimental
arm64 APK. `/try?version=5.5.1` selects the separate 5.5.1 preview. `?abi=armv7` and `?abi=universal` select other builds. It forwards
HTTP Range and If-Range headers without buffering so compatible downloaders can
resume. The preview does not replace `/dl` or the production latest release.
A preview is published only via an explicitly requested workflow dispatch;
release identity and ABI contents are checked first. It is not a guarantee of
connectivity or phone compatibility.

When Git-connected Pages uses the repository root as its project root, Pages
Functions must be in the top-level `functions/` directory, regardless of the
build output directory. The top-level `/try` handler re-exports the implementation
in `dlsite/functions/try.js`. A deploy with `dlsite` as the project root instead
finds the implementation directly.
