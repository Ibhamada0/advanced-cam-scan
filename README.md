# Advanced Cam Scan

**Advanced Cam Scan (ACS)** is a professional Arabic-first document scanner for Android, built with **React Native + TypeScript** and Google **ML Kit**. It detects page edges automatically, corrects perspective, enhances lighting, and exports to many formats — fully on-device, no account and no cloud.

> Developed by **Ibrahim / إبراهيم**

## Features

- **Smart auto scan** — ML Kit Document Scanner (full mode): automatic edge detection, perspective correction, lighting enhancement, gallery import, up to 100 pages per scan.
- **Auto enhancement** — shadow removal, background whitening, contrast and sharpening after every scan/import, EXIF orientation correction.
- **Scan modes** — documents, ID card (front + back on one page), book (split facing pages, right page first for Arabic books), QR & barcode scanning, PDF import into editable documents.
- **Professional photo editing** — filters (smart, document, enhance, photo, vivid, warm, cool, grayscale, black & white, sepia, invert), brightness/contrast/saturation/sharpness/temperature sliders, manual crop with aspect ratios, rotate, flip, drawn signature, annotations, text notes, watermark.
- **Document library** — search, sort, grid/list, folders, favorites, multi-select merge, split, duplicate, page reorder, simple PIN lock.
- **Export center** — PDF (A4/A5/A3/Letter/Legal, auto/portrait/landscape, quality levels, watermark, print), JPG, PNG, WEBP, TXT from OCR, **Word DOCX** (structured OCR text with optional embedded page images), and an all-in-one ZIP (PDF + TXT + DOCX + page images). Save to Downloads or share.
- **OCR** — on-device text recognition (English/Latin scripts) with copy and smart naming from the first line.
- **Arabic RTL interface** with dark mode, fully local storage.

## Known limits

- On-device OCR does not support Arabic (ML Kit limitation).
- Smart scanning and QR rely on up-to-date Google Play services.
- The PIN lock is a simple UI protection, not full file encryption.

## Build

Requirements: Node 20, Yarn, JDK 17, Android SDK 34, NDK 26.1.

```bash
yarn install
cd android
./gradlew assembleRelease
```

Output: `android/app/build/outputs/apk/release/app-release.apk`

## Automatic builds (GitHub Actions)

Every push to `main` builds the release APK and uploads it as a workflow artifact. Pushing a version tag publishes it as a GitHub Release:

```bash
git tag v2.0.0
git push origin v2.0.0
```

## License

[MIT](LICENSE) © Ibrahim
