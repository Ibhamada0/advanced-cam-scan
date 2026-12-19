# 📄 Advanced Cam Scan

**Advanced Cam Scan (ACS)** is a smart, professional document scanner for Android — Arabic-first RTL interface, automatic page detection and cropping, pro photo editing, and export to many formats including **Word**. Fully on-device: no account, no cloud, no ads.

> Developed by **IBHAMADA**

[![Build Android APK](https://github.com/Ibhamada0/advanced-cam-scan/actions/workflows/android.yml/badge.svg)](https://github.com/Ibhamada0/advanced-cam-scan/actions/workflows/android.yml)
[![Latest Release](https://img.shields.io/github/v/release/Ibhamada0/advanced-cam-scan)](https://github.com/Ibhamada0/advanced-cam-scan/releases/latest)

## ⬇️ Download

Get the latest APK from **[Releases](https://github.com/Ibhamada0/advanced-cam-scan/releases/latest)**.

The app checks for updates automatically on launch, and you can also check manually from **About → Check for updates** inside the app. Updates are downloaded from GitHub Releases and installed in place — all releases are signed with the same release key.

## ✨ Features

- **Smart auto scan** — ML Kit Document Scanner (full mode): automatic edge detection, perspective correction, lighting enhancement, gallery import, up to 100 pages per scan.
- **Auto enhancement** — shadow removal, background whitening, contrast and sharpening after every scan/import, EXIF orientation correction.
- **Scan modes** — documents, ID card (front + back on one page), book (split facing pages, right page first for Arabic books), QR & barcode scanning, PDF import into editable documents.
- **Professional photo editing** — filters (smart, document, enhance, photo, vivid, warm, cool, grayscale, black & white, sepia, invert), brightness/contrast/saturation/sharpness/temperature sliders, manual crop with aspect ratios, rotate, flip, drawn signature, annotations, text notes, watermark.
- **Document library** — search, sort, grid/list, folders, favorites, multi-select merge, split, duplicate, page reorder, simple PIN lock.
- **Export center** — PDF (A4/A5/A3/Letter/Legal, auto/portrait/landscape, quality levels, watermark, print), JPG, PNG, WEBP, TXT from OCR, **Word DOCX** (structured OCR text with optional embedded page images), and an all-in-one ZIP (PDF + TXT + DOCX + page images). Save to Downloads or share.
- **OCR** — on-device text recognition (English/Latin scripts) with copy and smart naming from the first line.
- **In-app updates** from GitHub Releases.
- **Arabic RTL interface** with dark mode, fully local storage.

## ⚠️ Known limits

- On-device OCR does not support Arabic (ML Kit limitation).
- Smart scanning and QR rely on up-to-date Google Play services.
- The PIN lock is a simple UI protection, not full file encryption.

## 🛠️ Build

Requirements: Node 20, Yarn, JDK 17, Android SDK 34, NDK 26.1.

```bash
yarn install
cd android
./gradlew assembleRelease
```

Output: `android/app/build/outputs/apk/release/app-release.apk`

Release signing is read from environment variables (`KEYSTORE_FILE`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`) when present, and falls back to the debug key for local builds.

## 🤖 Automatic builds (GitHub Actions)

Every push to `main` builds the signed release APK and uploads it as a workflow artifact. Pushing a version tag publishes a GitHub Release named after the version:

```bash
git tag v2.1.0
git push origin v2.1.0
```

Signing secrets (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`) are stored in GitHub Actions secrets — never commit a keystore to the repo.

## 📜 License

[MIT](LICENSE) © IBHAMADA

---

# 📄 Advanced Cam Scan — بالعربية

تطبيق ماسح مستندات ذكي واحترافي للأندرويد بواجهة عربية: قص تلقائي بتحديد حواف الصفحة، تحسين إضاءة وإزالة ظل، تعديل صور احترافي، وتصدير لصيغ كتير منها **Word**، وكل ده على الجهاز من غير حساب ولا سحابة.

> تطوير **IBHAMADA**

## ⬇️ التحميل

نزّل أحدث نسخة من **[Releases](https://github.com/Ibhamada0/advanced-cam-scan/releases/latest)**. التطبيق بيتحقق من التحديثات تلقائيًا عند الفتح، وتقدر تتحقق يدويًا من **حول التطبيق ← التحقق من التحديثات**، والتحديث بيتنزّل من GitHub ويتثبّت فوق النسخة الحالية.

## ✨ المميزات

- **مسح ذكي تلقائي** بـ ML Kit: تحديد حواف، تصحيح منظور، تحسين إضاءة، استيراد من المعرض، لحد 100 صفحة.
- **تحسين تلقائي**: إزالة ظل، تبييض خلفية، تباين وحدة، تصحيح اتجاه الصور.
- **أوضاع مسح**: مستندات، بطاقة هوية (وجهين في صفحة)، كتاب (تقسيم الصفحتين)، QR وباركود، استيراد PDF.
- **تعديل احترافي**: فلاتر كتير، منزلقات سطوع وتباين وتشبع وحدة وحرارة لون، قص وتدوير وقلب، توقيع، تعليق ورسم، علامة مائية.
- **مكتبة مستندات**: بحث وفرز ومجلدات ومفضلة ودمج وتقسيم ونسخ وإعادة ترتيب وقفل برقم سري.
- **مركز تصدير**: PDF بمقاسات وجودات مختلفة وطباعة، JPG وPNG وWEBP، نص TXT، **Word DOCX**، وZIP شامل.
- **استخراج نص OCR** إنجليزي على الجهاز مع نسخ وتسمية ذكية.
- **تحديث من داخل التطبيق** من GitHub، ووضع ليلي وحفظ محلي كامل.

## ⚠️ حدود معروفة

- OCR المحلي لا يدعم العربية.
- المسح الذكي وQR يحتاجان خدمات Google Play محدثة.
- القفل برقم سري حماية واجهة بسيطة، وليس تشفيرًا كاملًا للملفات.

## 📜 الترخيص

[MIT](LICENSE) © IBHAMADA
