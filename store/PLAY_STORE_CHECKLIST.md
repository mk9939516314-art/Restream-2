# Play Store checklist (RESTREAM)
1. Create a Google Play developer account (one-time fee) and a new app.
2. Upload `RESTREAM-release.aab` from GitHub Releases -> `release-latest`. Turn on **Play App Signing**.
3. Store listing: use `store/icon-512.png`, `store/feature-graphic.png`, and your own phone screenshots (min 2).
4. Privacy policy URL: host `store/privacy-policy.html` (for example on your Vercel site) and paste the URL.
5. Data safety form: email + password (account), stream keys (encrypted); no ads; no data sold.
6. Permissions declarations:
   - Foreground service types **mediaProjection** and **microphone**: explain "screen and voice live streaming started by the user".
   - "Display over other apps": floating live controls.
7. New personal accounts must run a **closed test with 12+ testers for 14 days** before Production.
8. Content rating questionnaire, target audience (13+), and app category (Video Players & Editors / Tools).
9. Keep `upload.jks` and its password safe. Never lose it, never post it.
