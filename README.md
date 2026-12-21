# HBMS Android apps (Trust Hosting)

Two small Android apps that open the billing system at https://billing.trust-hosting.com:

| App | Package | Opens |
|---|---|---|
| **HBMS Staff** (orange icon) | `com.trusthosting.hbms.staff` | `/staff/` — the dashboard (login + 2FA as on the web) |
| **Trust Hosting** (white icon) | `com.trusthosting.hbms.portal` | `/portal/` — the customer portal |

- Only `billing.trust-hosting.com` opens inside the app (https only). WhatsApp, email, phone and other sites open in their own apps.
- Logins stay saved; pull down at the top of a page to reload; Back goes back a page.
- Uploads work (payment proof, Excel import); PDFs, statements and Excel exports download to **Downloads**.
- 1.2: **fingerprint / face like bKash / Nagad** — open the app, touch the (under-display) fingerprint sensor or look at
  the phone, and you are in. Set it up when the app offers it right after a password sign-in (or on the site's
  "Fingerprint / face" page). Needs Android 10+ with fingerprint or face unlock turned on.
- 1.1: **Sign in with fingerprint or face** (passkeys, the phone's own unlock). Needs a recent Android System WebView
  and Google Play services; the site must serve `/.well-known/assetlinks.json` (HBMS v5.20 does).

## Build

GitHub Actions (`.github/workflows/android.yml`) builds unsigned release APKs on every push to `main` and keeps them
as the artifact **hbms-android-unsigned**, with `apksigner.jar`. Sign them with the Trust Hosting key (kept off GitHub):

```
java -jar apksigner.jar sign --ks trust-hosting-android.jks --ks-key-alias trusthosting \
     --out HBMS-Staff.apk app-staff-release-unsigned.apk
java -jar apksigner.jar verify --print-certs HBMS-Staff.apk
```

Updates must be signed with the **same key**, and `versionCode` in `android/app/build.gradle` raised by 1 —
otherwise Android will not install the update over the old app.
