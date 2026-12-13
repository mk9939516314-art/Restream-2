# RESTREAM
Android screen-streaming app (native, RootEncoder: MediaProjection → hardware H.264/AAC → RTMP/RTMPS),
Node/Postgres API (Render) and web dashboard (Vercel). APK is built by GitHub Actions.

Folders: `android/` app · `backend/` API · `web/` dashboard · `render.yaml` Render blueprint · `.github/workflows/android.yml`.

## Setup (≈ 6 clicks)
1. **GitHub**: put all these files in a repo on branch `main`. The Action builds the APK; download `RESTREAM.apk` from the repo's **Releases → latest**.
2. **Render**: New → **Blueprint** → pick the repo → **Apply**. Wait for "Live", copy the URL (https://restream-api-xxxx.onrender.com).
3. **Vercel**: Add New → Project → import repo → set **Root Directory** = `web` → Deploy.
4. Open the Vercel site, paste the Render URL, register, add a destination (RTMP URL + stream key).
5. Install the APK, enter the same Render URL + login, pick destination, **GO LIVE**.
