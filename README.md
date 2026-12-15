# Video Looper (Android)

Versi Android dari Video Looper + Musik.

## Cara build di Android Studio
1. Android Studio -> File > Open -> pilih folder ini.
2. Tunggu Gradle sync selesai (butuh internet).
3. Build > Build Bundle(s) / APK(s) > Build APK(s).
4. APK ada di app/build/outputs/apk/debug/app-debug.apk

## Cara build via GitHub Actions
Upload folder ini ke repo GitHub -> tab Actions -> "Build APK" -> unduh artifact.

## Catatan
- Selalu re-encode (tidak ada mode "cepat tanpa render ulang" seperti di versi Windows).
- Biarkan aplikasi terbuka selama render.
- Hasil disimpan di Movies/VideoLooper.
