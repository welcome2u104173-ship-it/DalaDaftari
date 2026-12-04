# Dala daftari

Obyektlardan ma'lumot yig'ish, tekshirish va AI tahlil uchun Android ilova (faqat Galaxy S26 Ultra, Android 16).

- Anketa, GPS, rasm, o'lchovlar (hajm/maydon avtomatik), ovozli izoh
- Ma'lumot telefonda oflayn saqlanadi, JSON/CSV eksport — `Download/DalaDaftari`
- Mahalliy qoidalar bilan tekshiruv + telefon ichidagi AI (Gemini Nano) tahlili

Tuzilishi: `app/src/main/assets/index.html` — ilova interfeysi, `Bridge.kt` — Gemini Nano, ovoz, fayllar, `MainActivity.kt` — WebView, GPS, kamera.

APK har `main` ga push qilinganda GitHub Actions'da yig'iladi (Actions → oxirgi ishga tushirish → Artifacts).
