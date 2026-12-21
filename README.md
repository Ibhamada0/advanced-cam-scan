# 📄 Advanced Cam Scan
> v4.9.2 makes auto detection/crop as strong as it can practically be offline: no open model stronger than DocAligner FastViT-SA24 (SmartDoc JI 0.9937, Apache-2.0) is available to bundle, so final detection is now an ensemble — all three DocAligner models (SA24/T8/LC100) vote, SA24 also runs on horizontally/vertically flipped copies (test-time augmentation, corners mapped back), agreeing quads are confidence-weighted and fused, and outlier quads are rejected instead of trusting the first confident cascade hit. It also fixes the review-screen defects from Ibrahim's screenshot: dewarp no longer allocates two full-resolution pixel arrays plus two bitmaps (~120 MB on a 3200px page, which OOM-failed as "model unavailable" on the phone) — the AADD/UVDoc grid remap now runs in 96-row strips with a few MB peak, transient model failures no longer brick the model for the process lifetime, and the failure message keeps the page untouched and asks to retry; and the review tool rows get bottom inset padding so the second row (including «ظل ذكي AI») is no longer clipped by the navigation bar. Ensemble logic was checked by simulation (noise/outlier votes); the decisive test remains Ibrahim's S23 Ultra: scan a page on a busy background, confirm the final crop matches the live frame, and run dewarp from the review screen.


> v4.9.1 fixes the screen you actually see right after scanning: the native post-capture review (Single and Batch) now has the full professional toolbar instead of only delete/original/black-and-white/enhance/rotate. A prominent **«✂ تعديل القص»** button opens a native manual crop editor on the full original capture with the current corners — drag the four large handles (grab-offset, no jump) with a magnifier, safe convex bounds that prevent the shape inverting or crossing, **auto re-detect** (DocAligner cascade with classical fallback) and **full frame**; applying re-crops from the full-resolution original and replays the current filter, cumulative rotation, dewarp and magic erases, cancelling changes nothing. The two scrollable tool rows also add retake, filters including **AI shadow removal** (GCDRNet with classical fallback; switching filters never cancels the edited crop), **dewarp** (AADD/UVDoc), **magic eraser** (drag a rectangle on the page), **OCR** (PP-OCR Arabic+English, copyable dialog), **table to Excel** (SLANet_plus + OOXML .xlsx shared via FileProvider) and **MRZ** reading (English OCR + ICAO 9303 parser dialog), with active filter states, numbered thumbnails with page badges, lazy model loading on first use only, Throwable guards with fallbacks, busy progress, and no new permissions. The decisive test is on the phone: scan in Single, edit the crop from the review screen, apply, then switch black-and-white/original and confirm the edited crop stays.
>
> v4.9 ships the model upgrades that proved worth it, all offline and lazily loaded with classical fallbacks and no new permissions: **AADD** (AAAI 2026, MIT, ~7.6 MB int8 TFLite, official weights SHA-256 verified) is now the primary page-unwarp model with an axial-alignment pass for tilted pages and UVDoc kept as fallback — on generated curved scenes grid MAE dropped 10–26% vs UVDoc. **Table extraction to real Excel**: SLANet_plus (PaddlePaddle, Apache-2.0, ~7.4 MB float32 TFLite, bit-identical output to the official ONNX on test tables) finds table structure, PP-OCR words fill the cells (RTL-aware), and a hand-written OOXML writer emits .xlsx with merged spans, header styling, numeric cells and RTL sheets (verified in LibreOffice/openpyxl); a geometric OCR fallback and a hallucination guard cover model failure and empty pages. **MRZ reading** for passports/IDs with no new model: English OCR + a full ICAO 9303 TD1/TD2/TD3 parser with check-digit-guided correction of common confusions (O/0, I/1…), never rewriting check digits themselves and reporting unverified instead of inventing data. **PP-OCRv6 tiny** (PaddlePaddle, Apache-2.0, ~1.9 MB) now does line detection and English recognition — on six generated scenes detection F1 0.983 vs v5 0.667 and English CER 0.09% vs 3.43%, and it recovers digits inside Arabic lines; PP-OCRv6 has no Arabic, so Arabic recognition stays on the official arabic_PP-OCRv5 model (a third-party Arabic v6 fine-tune was rejected: unofficial, Paddle-format only). **AI shadow removal** filter with GCDRNet (MIT weights, Apache-2.0 ONNX export, ~5.6 MB int8; PSNR 34.25 dB vs 24.99 classical on a generated shadow page) after fixing a real ONNX→TFLite zero-length-slice conversion bug, with classical fallback. **Classical magic eraser** (no model, MI-GAN deliberately not bundled over training-data licence terms): drag a rectangle over a stamp/signature/shadow and the background is reconstructed (18.47 dB inside the mask vs 10.62 white-fill on a generated document; text under the mask is not restored, original kept, undo works). APK grows by about 23 MB for the new models; that is the explicit cost of these upgrades. All figures are generated-scene/desktop measurements — the decisive test is Ibrahim's S23 Ultra with a real table, passport, curved book page and shadowed page.

> v4.8.2 adds clear **crop editing**: a «تعديل القص» button in post-scan review and page editing opens the full original capture with the current corners drawn on it; drag the four large handles with a magnifier, auto re-detect, or reset to the full frame. Applying re-crops from the full-resolution original while preserving filter and page state, cancelling changes nothing, and originals plus corners are saved with the document so the crop can be re-edited after reopening. Switching filters never loses the edited crop. The post-scan review is also polished: larger page preview with a page badge, numbered thumbnails, and grouped professional tools (page editing, text/signature, pages, export) including smart enhance, flip, duplicate page, share JPG and save to gallery — every tool functional.
>
> v4.8.1 is the unified release combining v4.8.0 and the v4.7.1 crop fix in one build (the two were published out of order, so v4.7.1 briefly appeared as the latest release). Everything below applies, and switching review filters never loses the crop.
>
> v4.8 adds the features that were missing versus FairScan / OSS Document Scanner / OpenScan / MakeACopy / ScanBridge, all as original in-app implementations (no competitor code, no new third-party PDF/sync library): **searchable PDF** with an invisible Arabic+English OCR text layer over the page image (PP-OCRv5 word boxes, embedded Tajawal font subset with ToUnicode, logical RTL extraction; on by default, toggle in Settings and in the export center), **word-by-word OCR review and correction** with confidence colours (green/amber/red, blue once edited, digit words outlined), re-OCR per page and manual edits that flow into TXT, Word and the searchable PDF, **real PDF password lock** at export (Standard Security V=4/R=4, AES-128 encryption of every string and stream, password confirmation; verified to require the password in poppler-based readers), **one-tap simple scan** (open, shoot, save a searchable PDF, full UI untouched), **WebDAV sync** to your own server (connection test, manual upload, optional upload-on-save; the password is stored encrypted with an AndroidKeyStore AES-GCM key and never logged), **auto-save / Inbox folder** via the system folder picker (no storage permission; new PDFs/images dropped in the folder import as documents, each file only once), and **network scanner eSCL/AirScan** (mDNS discovery plus manual host entry, capabilities-driven source/resolution/colour/duplex, real ScanJobs page download). Document search also matches corrected OCR text. Plain-HTTP LAN endpoints use a small built-in socket HTTP client so the app keeps `usesCleartextTraffic=false`; HTTPS uses system trust. New normal permissions only: `ACCESS_NETWORK_STATE` and `CHANGE_WIFI_MULTICAST_STATE` for scanner discovery. Embedded Tajawal font is OFL-licensed; everything else new is original code in this MIT project. Honest limits: eSCL depends on the scanner firmware honouring the standard (some models need their vendor app for ADF/duplex quirks), WebDAV needs a reachable server you control, and searchable-PDF text quality is OCR quality — which is exactly what the correction screen is for.
>
> v4.7.1 fixes crop loss when switching review filters: crop, filter, enhancement, rotation and unwarp are now non-destructive layers over the cropped page, so switching black-and-white/original/enhance back and forth never restores the full uncropped capture.

**Advanced Cam Scan (ACS)** is a smart, professional document scanner for Android — Arabic-first RTL interface, automatic page detection and cropping, pro photo editing, and export to many formats including **Word**. Fully on-device: no account, no cloud, no ads.

> v3.3 moves the scanner to a full native Android Activity (CameraX) after the React Native-embedded preview stayed black and the torch did not respond on a Galaxy S23 Ultra despite granted permission. The native camera screen keeps all modes visible, Batch inside normal scanning, count + thumbnails with review/edit/delete, a working torch + capture flash, and shows the real error with retry instead of a silent black preview.

> v4.7 (AI models plan, phase 2) adds offline page unwarping and stronger image cleanup. UVDoc (PaddlePaddle/PaddleOCR, Apache-2.0) is bundled as a ~7.6 MB int8 TFLite model: the official ONNX graph was cut to output its 45x31 deformation grid (no GridSample), converted ONNX -> TFLite with dynamic-range int8 weight quantization, and the grid is bilinearly upsampled and applied to the full-resolution page in Kotlin, preserving text detail. Book mode flattens each split page automatically, and a «فك انحناء» (unwarp) action in review/edit flattens curved documents on demand; the original page is kept whenever the model is unavailable or fails, and models load lazily on first use, never at launch. Premium enhancement gains strong shadow removal and deblur modes with before/after preview and adjustable strength, original preserved. On a generated curved page the int8 grid matched the ONNX original (MAE ~0.0015) and flattened the page; on a generated shadow scene background non-uniformity dropped from std ~22 to ~3.3 while text stayed dark. DocRes (MIT, Restormer, 15.2M parameters) was evaluated for this phase and deliberately not bundled: its official weights ship only as a 183 MB training checkpoint with no official ONNX/TFLite export, the inference weights alone are ~58 MB FP32, and its full-resolution transformer compute/memory profile is not reliable on a phone in TFLite; GCDRNet ONNX conversion was also attempted and failed shape validation in TFLite. Shadow removal, appearance enhancement, deblurring and black-and-white therefore remain the strong classical pipeline above rather than a fake AI button, and DocRes can be revisited if a verified mobile export appears.
>
> v4.6 (AI models plan, phase 1) makes offline PP-OCRv5 the primary OCR engine for Arabic and English: PP-OCRv5_mobile_det line detection (~1.4 MB) + arabic_PP-OCRv5_mobile_rec (~2.2 MB) + en_PP-OCRv5_mobile_rec (~2.2 MB) by PaddlePaddle/PaddleOCR (Apache-2.0), converted ONNX → TFLite with dynamic-range int8 weight quantization and bundled in the APK, fully on-device with no network at runtime. Arabic visual-order CTC output is reversed back to logical RTL and embedded digit/Latin tokens are merged from the English recognizer at their x-positions; reading order uses a geometric XY-cut (PP-DocLayout-S has no official ONNX release, so the layout model is deferred rather than shipping a community export). Models load lazily on first OCR use, never at launch, and any failure falls back to Tesseract/ML Kit. On a generated Arabic+English page PP-OCRv5 read all 8 lines correctly (digits inside Arabic lines recovered by the merge), while Tesseract ara+eng dropped two Arabic lines on the same page.
>
> v4.5 removes dark background rims from the final crop: the confident live outline the user saw is now authoritative — full-frame SA24 re-detection is reconciled against it and can no longer expand past it into a dark laptop/desk edge (expanded, shrunk or strongly disagreeing final quads fall back to the live corners; agreeing quads blend by confidence), and every final quad gets a small safe inner inset. Home/camera/review transitions no longer flicker or split (no activity slide transition, soft partial screen fade, review overlay fade-in).
>
> v4.4 bundles three offline DocAligner models (DocsaidLab, Apache-2.0, TensorFlow Lite, no network at runtime), each doing the task it is best at, with the mode selectable in Settings (نماذج الذكاء الاصطناعي): LCNet100 (~2.4 MB FP16, fastest) for the live outline, FastViT-T8 (~3.6 MB INT8) for a balanced live outline, and FastViT-SA24 (~25 MB mixed INT8/FP32, strongest — SmartDoc 2015 JI 0.9937 vs T8 0.9906 and LC100 0.9892) for the final capture/import crop. Modes: Auto smart (LC100 live + SA24 final), Fast (LC100 everywhere), Balanced (T8 live + SA24 final), Max accuracy (SA24 everywhere, adaptive analysis rate keeps the preview smooth). Final detection cascades SA24 → T8 → LC100 by confidence, then the classical engine. NNAPI is tried with automatic CPU fallback; models load lazily on first camera/crop use, never at app launch (v4.4.1 crash fix: the v4.4.0 GPU-delegate warm-up at startup could crash the app on open, so the GPU delegate was removed and every AI failure now falls back to the classical engine). The APK grows by roughly 29 MB for the two added models; that is the explicit cost of the strongest model plus per-task fusion.
>
> v4.3 adds a small offline AI model for document detection: DocAligner LCNet100 corner-heatmap model by DocsaidLab (Apache-2.0, ~2.4 MB TensorFlow Lite FP16, bundled in the APK) now drives the live outline, capture crop and imports entirely on-device with no network at runtime. Semantic corner heatmaps stay glued to the page over patterned cloth, keyboards and shadows; per-corner peak confidence gates acceptance (no-document scenes collapse to ~0.005), implausible geometry is rejected, and the classical multi-strategy engine remains as fallback whenever the model is unsure or unavailable. Evaluated alternatives: ML Kit Subject Segmentation (unbundled — model downloads via Play services, not fully offline on first use, and segments subjects rather than document corners), FairScan segmentation model (GPL-3.0, incompatible with this MIT project), DocAligner FastViT-SA24 (83 MB, too large), and ONNX Runtime Android (~24-28 MB AAR vs the much smaller TFLite runtime).
>
> v4.2 fixes outline inflation and page orientation: candidates are now scored on paper fill and on the border band just inside the perimeter (blank paper margin on a tight quad, cloth/desk on an inflated one), near-tied candidates prefer the smallest quad, and the outline is inset slightly so no dark background rim survives the crop. Document/book guidance says "move back" only when a corner is really cut off by the preview edge, so auto-capture fires while the whole page is visible. A portrait document crop is never rotated 90/270 on text evidence — only a clear 180 verdict flips it, judged by consistent ML Kit lines or Tesseract Arabic+English OCR scoring — and landscape document crops are re-ordered to portrait before that check.

> v4.1 fixes post-capture cropping: the confident live outline corners are now passed into capture processing and mapped from the analysis frame into the full-resolution capture, so a page the preview locked onto is perspective-cropped even when full-frame re-detection misses on patterned backgrounds; EXIF orientation is baked with downsampling (huge captures no longer fail silently and stay sideways), text-direction straightening runs on the cropped page, and a genuine crop failure opens review with a clear message instead of silently saving the full frame.
>
> v4.0 rebuilds the experience in the style of a reference scanner video (original implementation, no CamScanner code/assets): thin teal-green live outline glued to the page with adaptive temporal tracking and jump rejection, camera screen with close/flash/enhance/HD/menu, Single/Batch capsule, horizontal mode strip (Text/Word/Sign/Scan/Smart Erase/ID/Passport/Book/QR), All Features + round capture + Import Images/Files, Batch thumbnail counter with Modify/Complete/undo, post-scan review (editable title, Add, page navigation, filter thumbnails with apply-to-all, retake/rotate/crop/extract text/sign/manage pages, confirm), document page grid with Add/Edit/Share/To Word/Sign and share as PDF/Word/long image/separate images/separate PDFs with compression, home with search + quick tools + recent documents, bottom navigation (Home/Documents/Tools/Me), and a categorized Tools page (Scan/Import/Convert/Edit/Utilities). Excel/PowerPoint export and generic Office import are not included yet (no reliable on-device implementation in this build); no fake buttons are shown for them. (PDF password lock arrived in v4.8.) The fixed guide frame still appears only for ID card and passport.

> Developed by **IBHAMADA**

[![Build Android APK](https://github.com/Ibhamada0/advanced-cam-scan/actions/workflows/android.yml/badge.svg)](https://github.com/Ibhamada0/advanced-cam-scan/actions/workflows/android.yml)
[![Latest Release](https://img.shields.io/github/v/release/Ibhamada0/advanced-cam-scan)](https://github.com/Ibhamada0/advanced-cam-scan/releases/latest)

## ⬇️ Download

Get the latest APK from **[Releases](https://github.com/Ibhamada0/advanced-cam-scan/releases/latest)**.

The app checks for updates automatically on launch, and you can also check manually from **About → Check for updates** inside the app. A professional update sheet shows the new/current version, download size, release date and formatted release notes; while downloading it shows a live progress bar with percentage, downloaded/total MB, real network speed and estimated time remaining, with cancel and retry. Updates are downloaded from GitHub Releases and installed in place — all releases are signed with the same release key.

## ✨ Features

- **In-app camera** — a dedicated CameraX scanner inside the app: all modes (document, ID card, passport, book, QR) are visible on the camera page and switch without leaving, with a guide frame per mode and torch. **Batch is an option inside normal scanning**: turn it on to capture page after page without leaving the camera; the scanned count and page thumbnails sit at the bottom, and tapping them opens a review to edit (corners/filters/rotate), delete, scan another page, then finish and save. Pages are saved upright automatically (camera rotation + EXIF baked into pixels, verified by text direction) in portrait or landscape.
- **Auto straightening** — every scanned/imported page is checked for sideways or upside-down text (Arabic + English) and rotated upright automatically.
- **Smart auto crop (v3.4, live-outline fix v3.5, professional live preview v3.6)** — a multi-strategy document detector: Canny-style edges (blur, Sobel, non-maximum suppression, hysteresis), Otsu and adaptive thresholds in both polarities, and a low-saturation paper mask each propose candidate quads (polygon approximation, hull extremes, minimum-area rectangles); every candidate is scored on perimeter edge support, inside/outside contrast, corner angles, opposite-side ratios, area and aspect, and the winner's sides are refined by line fitting before perspective correction. The same engine drives the live outline (smoothed so it glides instead of jumping), capture cropping and gallery imports. When confidence is low it keeps the full frame instead of applying a wrong crop; manual corner refinement with a magnifier is always available. Implemented in plain Kotlin — no OpenCV native weight. v3.5 fixes the live outline: analysis frames are converted YUV→RGB inside the preview crop rect (colour is no longer discarded, so a bright laptop screen no longer wins over white paper), candidates are scored on centre/guide proximity and paper brightness/saturation, the outline is mapped through the PreviewView FILL_CENTER crop instead of being stretched, low-confidence outlines draw amber, guidance tells you to move back when the page exceeds the guide, and auto-capture only fires for a confident quad fully inside the guide. v3.6 polishes the camera preview professionally: glass controls with soft gradient scrims, a detection-state pill (searching / move closer / move back / hold still / ready), and a live outline with corner brackets, soft fill, an in-quad scan sweep and frame-interpolated gliding with fade in/out. The fixed guide frame now appears only in ID-card and passport modes; document, book and QR modes show only the moving live outline with no fixed box.
- **Original quality preserved** — scans/imports are saved untouched at full resolution by default (no recompression); optional gentle enhancement (partial shadow removal blended with the original) can be enabled in Settings. EXIF orientation correction.
- **Scan modes** — documents, guided ID card (front then back with preview and retake, arranged elegantly on one A4 page), passport page (125×88 mm), book (split facing pages, right page first for Arabic books), QR & barcode scanning, PDF import into editable documents.
- **Professional photo editing** — filters (smart, document, enhance, photo, vivid, warm, cool, grayscale, black & white, sepia, invert), brightness/contrast/saturation/sharpness/temperature sliders, manual crop with aspect ratios, rotate, flip, drawn signature, annotations, text notes, watermark.
- **Document library** — search, sort, grid/list, folders, favorites, multi-select merge, split, duplicate, page reorder, simple PIN lock.
- **Export center** — PDF (A4/A5/A3/Letter/Legal, auto/portrait/landscape, quality levels, watermark, print), JPG, PNG, WEBP, TXT from OCR, **Word DOCX** (structured OCR text with optional embedded page images), and an all-in-one ZIP (PDF + TXT + DOCX + page images). Save to Downloads or share.
- **Searchable PDF + password lock (v4.8)** — invisible Arabic/English OCR text layer over the page image for search/copy in any reader (default on), and optional real AES-128 password encryption at export with confirmation.
- **OCR correction (v4.8)** — word-by-word review with confidence colours, re-OCR and manual edits (digits/names highlighted); corrected text is what TXT, Word and searchable PDF use, and document search matches it.
- **Simple scan (v4.8)** — one-tap: shoot and save a searchable PDF, without losing the full interface.
- **WebDAV + auto-save/Inbox folder (v4.8)** — sync scans to your own WebDAV server (test, manual or on-save upload, Keystore-encrypted password) and/or a user-picked folder that also works as an import Inbox.
- **Network scanner eSCL/AirScan (v4.8)** — auto-discovery on the LAN or manual host, source (platen/ADF), resolution, colour and duplex from the scanner's own capabilities, scanned straight into a document.
- **OCR** — offline **PP-OCRv5** AI models (PaddlePaddle, Apache-2.0) for Arabic and English text recognition on-device, no internet, with geometric reading order, language picker (Arabic / English / Arabic+English), copy and smart naming; Tesseract/ML Kit remain as fallback. Arabic text exports to TXT and Word with proper RTL paragraphs.
- **Scan-type picker** inside the scan flow (document, ID card, passport, book, QR) with guidance for each mode.
- **Royal-blue app icon** — luxury royal gradient, white document with gold scan corners and scan line, all densities + adaptive icon.
- **Professional in-app updates** from GitHub Releases — version/size/date/notes sheet, live progress with percentage, downloaded MB, network speed and ETA, cancel/retry.
- **Themes** — appearance (light / dark / follow device, light by default) is fully separate from color themes (emerald, royal blue, purple, orange, pink, gold, black): changing the color never switches dark mode on. Familiar scanner-style home screen with a prominent center scan button. Professional **Tajawal** Arabic font embedded in the app.
- **Premium interface (v2.5, layout fixes in v2.6, stable corner-drag cropping in v2.7 (no jump/jitter, large touch targets, anti-crossing limits, magnifier): full-width RTL gradient headers with no clipping, no overlapping empty-state/floating buttons, pill tab indicator, fixed adjustment/enhancement sliders, scrollable bottom sheets with fixed Apply/Cancel, full QA review of all screens/flows)** — gradient hero header with live stats, glass quick actions, soft-shadow cards, floating bottom bar with a prominent gradient scan button, and smooth transitions. Arabic RTL, Tajawal font, color themes fully separate from light/dark/system appearance, fully local storage.

## ⚠️ Known limits

- OCR is best on clear printed text; handwriting and poor-quality photos are less accurate.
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

نزّل أحدث نسخة من **[Releases](https://github.com/Ibhamada0/advanced-cam-scan/releases/latest)**. التطبيق بيتحقق من التحديثات تلقائيًا عند الفتح، وتقدر تتحقق يدويًا من **حول التطبيق ← التحقق من التحديثات**. نافذة تحديث احترافية تعرض الإصدار الجديد والحالي وحجم التحميل وتاريخ الإصدار وملاحظات التحديث، وعند التحديث يفتح رابط التنزيل الرسمي في المتصفح (بدون إذن تثبيت حزم، توافقًا مع Play Protect) ويتثبّت فوق النسخة الحالية.

## ✨ المميزات

- **كاميرا داخل التطبيق**: شاشة مسح مخصصة وكل المودات (مستند، بطاقة، باسبور، كتاب، QR) ظاهرة في صفحة الكاميرا وتتبدل بدون خروج، مع إطار توجيه وفلاش. **Batch أوبشن داخل الاسكان العادي**: فعّله وتمسح ورقة ورا التانية من غير خروج، وعدد الصور ومصغراتها ظاهرين تحت، والضغط عليهم يفتح مراجعة تعدّل أو تمسح أو تمسح ورقة تانية ثم تحفظ. الصفحة بتتحفظ معدولة تلقائيًا بالطول أو العرض.
- **تعديل اتجاه تلقائي**: كل صفحة ممسوحة أو مستوردة بتتفحص لو النص جانبي أو مقلوب (عربي وإنجليزي) وبتتعدل لوحدها.
- **تحديد حي والتقاط تلقائي**: حدود المستند بتترسم فوق المعاينة أثناء المسح، وعند ثباته بيتلقط لوحده (مفتاح تشغيل/إيقاف، وبدون تكرار مزعج في Batch). **قص تلقائي ذكي (v3.4، إصلاح التحديد الحي v3.5، معاينة حية احترافية v3.6)**: محرك كشف مستندات متعدد الاستراتيجيات — حواف بأسلوب Canny وعتبات Otsu وتكيفية بالقطبيتين وقناع ورق منخفض التشبع — يقترح مرشحين ويقيّم كل مرشح بدعم الحواف على المحيط والتباين والزوايا والمساحة ونسبة الأبعاد، ثم ينقّح الجوانب بملاءمة خطوط قبل تصحيح المنظور. نفس المحرك للتحديد الحي (منعّم بدون قفز) وقص الالتقاط وصور المعرض، وعند انخفاض الثقة يحتفظ بالإطار الكامل بدل قص خاطئ، مع تعديل زوايا يدوي بمكبر دائمًا. في v3.6 صفحة الكاميرا اتصقلت احترافيًا: أزرار زجاجية وتدرجات ناعمة وحبة حالة للتحديد (بحث/قرّب/بعّد/ثبّت/جاهز) وتحديد حي بزوايا مميزة وتعبئة شفافة وخط مسح داخل الورقة وحركة سلسة بدون قفز. المربع الثابت يظهر فقط في مود بطاقة الهوية والباسبور، أما المستند والكتاب وQR فيظهر التحديد الحي المتحرك فقط بدون مربع ثابت.
- **حفظ الجودة الأصلية**: المسح والاستيراد بيتحفظوا كما هما بدقة كاملة افتراضيًا بدون إعادة ضغط، والتحسين الخفيف اختياري من الإعدادات.
- **أوضاع مسح**: مستندات، بطاقة هوية موجّهة (وجه ثم ظهر مع معاينة وإعادة تصوير، وترتيب أنيق في صفحة A4)، جواز سفر (125×88 مم)، كتاب (تقسيم الصفحتين)، QR وباركود، استيراد PDF.
- **تعديل احترافي**: فلاتر كتير، منزلقات سطوع وتباين وتشبع وحدة وحرارة لون، قص وتدوير وقلب، توقيع، تعليق ورسم، علامة مائية.
- **مكتبة مستندات**: بحث وفرز ومجلدات ومفضلة ودمج وتقسيم ونسخ وإعادة ترتيب وقفل برقم سري.
- **مركز تصدير**: PDF بمقاسات وجودات مختلفة وطباعة، JPG وPNG وWEBP، نص TXT، **Word DOCX**، وZIP شامل.
- **استخراج نص OCR عربي وإنجليزي** على الجهاز بنماذج PP-OCRv5 الذكية أوفلاين بدون إنترنت، مع اختيار اللغة (عربي/إنجليزي/عربي+إنجليزي) وترتيب قراءة هندسي وتصدير Word باتجاه RTL سليم، وTesseract وML Kit احتياطيًا.
- **ثيمات كتير**: المظهر (فاتح/ليلي/حسب الجهاز، والافتراضي فاتح) منفصل تمامًا عن لون الثيم (أخضر، أزرق، بنفسجي، برتقالي، وردي، ذهبي، أسود) — تغيير اللون لا يفعّل الليلي أبدًا، وواجهة جديدة كليًا من الإصدار 2.5 مع إصلاحات تخطيط في 2.6 وسحب زوايا قص ثابت وسلس في 2.7 بدون قفز أو اهتزاز: هيدر بتدرّج لوني وإحصائيات حية، أزرار مسح سريعة زجاجية، بطاقات بظلال ناعمة، شريط سفلي عائم وزر مسح متدرّج بارز في المنتصف، وخط **Tajawal** العربي الاحترافي مضمّن داخل التطبيق.
- **تحديث احترافي من داخل التطبيق** من GitHub عبر المتصفح بدون إذن تثبيت حزم، وأيقونة ملكية زرقاء فاخرة بلمسة ذهبية، وحفظ محلي كامل.

## ⚠️ حدود معروفة

- OCR أدق على النص المطبوع الواضح، وأضعف على خط اليد والصور الرديئة.
- المسح الذكي وQR يحتاجان خدمات Google Play محدثة.
- القفل برقم سري حماية واجهة بسيطة، وليس تشفيرًا كاملًا للملفات.

## 📜 الترخيص

[MIT](LICENSE) © IBHAMADA

## Open-source components

- CameraX, ML Kit (document/text/barcode) — Google, Apache-2.0 / Play services terms
- PP-OCRv5 OCR models by PaddlePaddle/PaddleOCR (PP-OCRv5_mobile_det, arabic_PP-OCRv5_mobile_rec, en_PP-OCRv5_mobile_rec), converted ONNX → TFLite with dynamic-range int8 weight quantization and bundled offline — Apache-2.0
- Tesseract OCR + Tesseract4Android (Arabic `ara` data, fallback) — Apache-2.0
- ZXing core (QR/barcode fallback) — Apache-2.0
- UVDoc document-unwarping model by PaddlePaddle/PaddleOCR, graph cut to grid output, converted ONNX -> TFLite int8 (~7.6 MB) and bundled offline — Apache-2.0
- DocAligner document-corner models by DocsaidLab (https://github.com/DocsaidLab/DocAligner), converted to TensorFlow Lite and bundled offline — Apache-2.0: LCNet100 FP16 (~2.4 MB), FastViT-T8 INT8 (~3.6 MB), FastViT-SA24 mixed INT8/FP32 (~25 MB); TensorFlow Lite runtime — Apache-2.0
- React Native, AsyncStorage, react-native-svg — MIT
- Tajawal font — SIL Open Font License 1.1
- Document detection combines the offline AI corner model above with an original multi-strategy classical engine (Canny-style edges, Otsu/adaptive thresholds, component polygon approximation, candidate scoring, line-fit refinement) implemented in plain Kotlin without bundling OpenCV; the classical engine is the fallback when model confidence is low.

Evaluated and not adopted: GPL/AGPL scanners (ScanLens, PixelScan/FairScan model, Scanly, iText) for license incompatibility with this MIT project; OpenCV Android (~30MB native) for size; ML Kit modal scanner wrappers (react-native-document-scanner-plugin, MIT) because the in-app camera replaces the modal flow; zynkware Document-Scanning SDK (MIT but unmaintained since 2020, old OpenCV).


## Google Play Protect

Advanced Cam Scan is distributed outside Google Play and is not yet registered
with Google's Android developer verification, so Play Protect may show a
warning when installing the APK. To reduce false-positive risk the app does
**not** request `REQUEST_INSTALL_PACKAGES` or storage permissions; in-app
updates open the official GitHub release asset in your browser instead of
installing packages itself. Only install from the official releases page and
verify the published MD5 for each release. The guaranteed path to remove the
warning is registering the package with a verified developer account
(Android Developer Console / Play Console) or publishing on Google Play:
https://developer.android.com/developer-verification/guides
