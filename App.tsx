import React, {useCallback, useEffect, useMemo, useRef, useState} from 'react';
import {
  ActivityIndicator, Alert, Animated, Dimensions, FlatList, I18nManager, Image,
  DeviceEventEmitter, Linking, Modal, NativeModules, PanResponder, Pressable, ScrollView, StatusBar, StyleSheet,
  PermissionsAndroid, Platform, requireNativeComponent, Text as RNText, TextInput as RNTextInput, useColorScheme, View,
} from 'react-native';
import AsyncStorage from '@react-native-async-storage/async-storage';
import Svg, {Circle, Defs, LinearGradient, Path, Polyline, Rect, Stop} from 'react-native-svg';
import {
  VISION_TASKS, VisionStatus, VisionTask, releaseVision, runVisionTask,
  stopVision, visionStatus,
} from './vision';

// الواجهة عربية RTL دائمًا بغض النظر عن لغة الجهاز، حتى لا تنقلب القوائم
I18nManager.allowRTL(true);
I18nManager.forceRTL(true);

// خط Tajawal الاحترافي مضمّن داخل التطبيق (assets/fonts) — يطبق على كل النصوص
function fontForWeight(weight: any): string {
  const w = parseInt(String(weight || '400'), 10);
  if (weight === 'bold' || w >= 800) return 'Tajawal-ExtraBold';
  if (w >= 700) return 'Tajawal-Bold';
  if (w >= 500) return 'Tajawal-Medium';
  return 'Tajawal-Regular';
}
const Text = (props: any) => {
  const flat: any = StyleSheet.flatten(props.style) || {};
  return (
    <RNText
      {...props}
      style={[{fontFamily: fontForWeight(flat.fontWeight), writingDirection: 'rtl'}, props.style, {fontWeight: 'normal'}]}
    />
  );
};
const TextInput = (props: any) => {
  const flat: any = StyleSheet.flatten(props.style) || {};
  return (
    <RNTextInput
      {...props}
      style={[{fontFamily: fontForWeight(flat.fontWeight || '500'), writingDirection: 'rtl'}, props.style, {fontWeight: 'normal'}]}
    />
  );
};

const Native = NativeModules.ScanNative;
// Scanner runs as a full native Activity (ScannerActivity) since v3.2:
// the RN-embedded CameraX preview stayed black on the user's S23 Ultra.
type CamPage = {path: string; originalPath: string; corners: number[]; basePath?: string; filter?: string};
const CAM_MODES = [
  ['document', 'scan', 'مستند', 'خلّي المستند كله جوه الإطار'],
  ['id', 'id', 'بطاقة', 'صوّر وجه البطاقة الأول وبعدين ظهرها'],
  ['passport', 'passport', 'باسبور', 'صفحة البيانات مستوية بدون لمعة'],
  ['book', 'book', 'كتاب', 'افتح الكتاب على صفحتين متقابلتين'],
  ['qr', 'barcode', 'QR', 'وجّه الكاميرا على الكود'],
] as const;
const APP_VERSION = '4.10.3';
const UPDATE_REPO = 'Ibhamada0/advanced-cam-scan';
function compareVersions(a: string, b: string): number {
  const pa = a.replace(/^v/i, '').split('.').map(n => parseInt(n, 10) || 0);
  const pb = b.replace(/^v/i, '').split('.').map(n => parseInt(n, 10) || 0);
  for (let i = 0; i < Math.max(pa.length, pb.length); i++) {
    const d = (pa[i] || 0) - (pb[i] || 0);
    if (d !== 0) return d;
  }
  return 0;
}
const {width: W, height: H} = Dimensions.get('window');
type UpdateInfo = {version: string; size: number; date: string; notes: string; url: string; name: string};
type UpdatePhase = 'checking' | 'available' | 'downloading' | 'installing' | 'uptodate' | 'error';
function fmtMB(bytes: number): string {
  if (!bytes || bytes < 0) return '—';
  return (bytes / 1048576).toFixed(bytes >= 104857600 ? 0 : 1) + ' MB';
}
function fmtSpeed(bps: number): string {
  if (!bps || bps <= 0) return '—';
  if (bps >= 1048576) return (bps / 1048576).toFixed(1) + ' MB/s';
  return Math.max(1, Math.round(bps / 1024)) + ' KB/s';
}
function fmtEta(sec: number): string {
  if (!sec || sec < 0 || !isFinite(sec)) return '—';
  if (sec < 60) return Math.ceil(sec) + ' ثانية';
  const m = Math.floor(sec / 60); const r = Math.ceil(sec % 60);
  return m + ' دقيقة' + (r ? ' و' + r + ' ثانية' : '');
}
function cleanNotes(body: string): string {
  return String(body || '')
    .replace(/\r/g, '')
    .split('\n')
    .map(l => l.replace(/^#{1,6}\s*/, '').replace(/^[-*]\s+/, '• ').replace(/\*\*(.+?)\*\*/g, '$1').replace(/`([^`]+)`/g, '$1').trimEnd())
    .filter((l, i, a) => l.trim() !== '' || (i > 0 && a[i - 1].trim() !== ''))
    .join('\n').trim().slice(0, 1500);
}


type OcrWord = {t: string; c: number; x: number; y: number; w: number; h: number; edited?: boolean};
type OcrPageData = {text: string; words: OcrWord[]; correctedAt?: number};
type PageMeta = {original?: string; corners?: number[]; filter?: string};
type Doc = {id: string; title: string; folder: string; createdAt: number; updatedAt: number; pages: string[]; favorite: boolean; ocrPages?: (OcrPageData | null)[]; pageMeta?: PageMeta[]};
type Screen = 'home' | 'documents' | 'folders' | 'settings' | 'doc' | 'edit' | 'about' | 'tools' | 'account' | 'review';
type ReviewAfter = 'pdf' | 'word' | 'ocr' | null;
type Filter = 'original' | 'magic' | 'document' | 'enhance' | 'photo' | 'vivid' | 'warm' | 'cool' | 'gray' | 'bw' | 'sepia' | 'invert';

const FILTERS: {key: Filter; label: string; hint: string}[] = [
  {key: 'original', label: 'أصلي', hint: 'بدون تعديل'},
  {key: 'magic', label: 'ذكي', hint: 'إزالة ظل'},
  {key: 'enhance', label: 'تحسين', hint: 'إضاءة وتباين'},
  {key: 'gray', label: 'رمادي', hint: 'تدرج رمادي'},
  {key: 'bw', label: 'أبيض وأسود', hint: 'نص حاد'},
  {key: 'document', label: 'مستند', hint: 'خلفية بيضاء'},
  {key: 'photo', label: 'صورة', hint: 'ألوان طبيعية'},
  {key: 'vivid', label: 'زاهي', hint: 'تشبع قوي'},
  {key: 'warm', label: 'دافئ', hint: 'حرارة لون'},
  {key: 'cool', label: 'بارد', hint: 'حرارة لون'},
  {key: 'sepia', label: 'سيبيا', hint: 'كلاسيكي'},
  {key: 'invert', label: 'عكس', hint: 'نيجاتيف'},
];
// فلاتر شاشة المراجعة بعد المسح — كلها منفذة بدوال Native الحالية فقط
const REVIEW_FILTERS: {key: string; label: string; tint: string}[] = [
  {key: 'original', label: 'أصلي', tint: 'transparent'},
  {key: 'lighten', label: 'تفتيح', tint: 'rgba(255,255,255,0.35)'},
  {key: 'enhance', label: 'تحسين', tint: 'rgba(11,155,126,0.18)'},
  {key: 'magic', label: 'سحري', tint: 'rgba(124,58,237,0.20)'},
  {key: 'noshadow', label: 'بدون ظل', tint: 'rgba(37,99,235,0.16)'},
  {key: 'document', label: 'مستند', tint: 'rgba(255,255,255,0.22)'},
  {key: 'bw', label: 'أبيض وأسود', tint: 'rgba(0,0,0,0.28)'},
  {key: 'gray', label: 'رمادي', tint: 'rgba(120,120,120,0.35)'},
  {key: 'photo', label: 'صورة', tint: 'rgba(234,88,12,0.16)'},
  {key: 'vivid', label: 'زاهي', tint: 'rgba(219,39,119,0.20)'},
  {key: 'warm', label: 'دافئ', tint: 'rgba(245,158,11,0.25)'},
  {key: 'cool', label: 'بارد', tint: 'rgba(56,189,248,0.25)'},
  {key: 'sepia', label: 'سيبيا', tint: 'rgba(146,64,14,0.30)'},
  {key: 'invert', label: 'عكس', tint: 'rgba(20,20,40,0.45)'},
];
const DEFAULT_FOLDERS = ['الكل', 'شخصي', 'شغل', 'فواتير', 'هوية وأوراق'];
type Theme = {bg: string; card: string; text: string; sub: string; line: string; primary: string; primaryDark: string; soft: string; danger: string; header: string; onHeader: string; chip: string};
const mk = (primary: string, primaryDark: string, header: string, onHeader: string, softL: string, softD: string, bgL: string, bgD: string): {light: Theme; dark: Theme} => ({
  light: {bg: bgL, card: '#FFFFFF', text: '#141A24', sub: '#5F6B7A', line: '#E4E9F0', primary, primaryDark, soft: softL, danger: '#E5484D', header, onHeader, chip: softL},
  dark: {bg: bgD, card: '#171E28', text: '#EEF3F8', sub: '#9AA8B8', line: '#26313F', primary, primaryDark: primary, soft: softD, danger: '#FF6B6F', header, onHeader, chip: '#1E2836'},
});
// ثيمات ألوان فقط — منفصلة تمامًا عن وضع فاتح/ليلي/حسب الجهاز
const THEMES: {key: string; label: string; swatch: string; palettes: {light: Theme; dark: Theme}}[] = [
  {key: 'green', label: 'زمردي', swatch: '#0B9B7E', palettes: mk('#0B9B7E', '#07755F', '#0A3D34', '#A9D8CE', '#E2F4EF', '#12332B', '#F3F7F5', '#0C1412')},
  {key: 'blue', label: 'ملكي', swatch: '#2563EB', palettes: mk('#2563EB', '#1D4ED8', '#12275E', '#B9CDFF', '#E4EBFE', '#16294F', '#F2F5FC', '#0B111E')},
  {key: 'purple', label: 'بنفسجي', swatch: '#7C3AED', palettes: mk('#7C3AED', '#6D28D9', '#2E1065', '#D3BFFF', '#EFE7FE', '#2A1850', '#F6F2FC', '#120B20')},
  {key: 'orange', label: 'برتقالي', swatch: '#EA580C', palettes: mk('#EA580C', '#C2410C', '#571F04', '#FFC9A3', '#FDEBDD', '#47220D', '#FBF5F0', '#1A110A')},
  {key: 'pink', label: 'وردي', swatch: '#DB2777', palettes: mk('#DB2777', '#BE185D', '#500724', '#FBC0DA', '#FCE7F1', '#471228', '#FBF2F7', '#1B0C14')},
  {key: 'gold', label: 'ذهبي', swatch: '#B8860B', palettes: mk('#B8860B', '#96690A', '#3D2C02', '#F2D98C', '#F7EFD2', '#3A2E10', '#FAF7EE', '#171208')},
  {key: 'amoled', label: 'أسود', swatch: '#000000', palettes: {
    light: mk('#17C39E', '#0B9B7E', '#000000', '#8FD8C6', '#E2F4EF', '#0A1F1A', '#FFFFFF', '#000000').light,
    dark: {bg: '#000000', card: '#0A0A0A', text: '#F5F5F5', sub: '#9A9A9A', line: '#222222', primary: '#17C39E', primaryDark: '#17C39E', soft: '#0A1F1A', danger: '#FF6B6F', header: '#000000', onHeader: '#8FD8C6', chip: '#141414'},
  }},
];
const OCR_LANGS: {key: string; label: string}[] = [
  {key: 'ara', label: 'عربي'},
  {key: 'eng', label: 'إنجليزي'},
  {key: 'ara+eng', label: 'عربي + إنجليزي'},
];

function Icon({name, size = 22, color = '#12211D', sw = 1.9}: {name: string; size?: number; color?: string; sw?: number}) {
  const p: Record<string, React.ReactNode> = {
    scan: (<><Path d="M4 8V5a1 1 0 0 1 1-1h3M16 4h3a1 1 0 0 1 1 1v3M20 16v3a1 1 0 0 1-1 1h-3M8 20H5a1 1 0 0 1-1-1v-3" /><Path d="M4 12h16" /></>),
    camera: (<><Path d="M4 8h3l2-3h6l2 3h3v11H4z" /><Circle cx="12" cy="13" r="3.4" /></>),
    image: (<><Rect x="3" y="5" width="18" height="14" rx="2" /><Circle cx="8.5" cy="10" r="1.6" /><Path d="M21 16l-5-5-9 9" /></>),
    folder: (<Path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z" />),
    search: (<><Circle cx="11" cy="11" r="7" /><Path d="M21 21l-4.3-4.3" /></>),
    grid: (<><Rect x="4" y="4" width="7" height="7" rx="1.5" /><Rect x="13" y="4" width="7" height="7" rx="1.5" /><Rect x="4" y="13" width="7" height="7" rx="1.5" /><Rect x="13" y="13" width="7" height="7" rx="1.5" /></>),
    list: (<Path d="M8 6h13M8 12h13M8 18h13M3.5 6h.01M3.5 12h.01M3.5 18h.01" />),
    sort: (<Path d="M7 4v13M4 14l3 3 3-3M17 20V7M14 10l3-3 3 3" />),
    moon: (<Path d="M20 14.5A8.5 8.5 0 1 1 9.5 4a7 7 0 0 0 10.5 10.5z" />),
    sun: (<><Circle cx="12" cy="12" r="4" /><Path d="M12 2v2M12 20v2M2 12h2M20 12h2M4.5 4.5l1.4 1.4M18.1 18.1l1.4 1.4M19.5 4.5l-1.4 1.4M5.9 18.1l-1.4 1.4" /></>),
    plus: (<Path d="M12 5v14M5 12h14" />),
    file: (<><Path d="M7 3h7l5 5v13H7z" /><Path d="M14 3v5h5" /></>),
    share: (<><Circle cx="6" cy="12" r="2.5" /><Circle cx="18" cy="6" r="2.5" /><Circle cx="18" cy="18" r="2.5" /><Path d="M8.2 10.8l7.6-3.6M8.2 13.2l7.6 3.6" /></>),
    trash: (<Path d="M4 7h16M9 7V4h6v3M6 7l1 13h10l1-13M10 11v6M14 11v6" />),
    edit: (<Path d="M4 20h4L20 8l-4-4L4 16zM13.5 6.5l4 4" />),
    x: (<Path d="M6 6l12 12M18 6L6 18" />),
    check: (<Path d="M4 12.5l5 5L20 6.5" />),
    back: (<Path d="M9 5l7 7-7 7" />),
    forward: (<Path d="M15 5l-7 7 7 7" />),
    star: (<Path d="M12 3.5l2.6 5.3 5.9.9-4.3 4.1 1 5.8-5.2-2.7-5.2 2.7 1-5.8L3.5 9.7l5.9-.9z" />),
    rotateL: (<><Path d="M4 10a8 8 0 1 1-1 6" /><Path d="M3 4v6h6" /></>),
    rotateR: (<><Path d="M20 10a8 8 0 1 0 1 6" /><Path d="M21 4v6h-6" /></>),
    text: (<Path d="M5 6V4h14v2M12 4v16M9 20h6" />),
    download: (<Path d="M12 4v11M7 11l5 5 5-5M4 20h16" />),
    wand: (<Path d="M6 21L18 9M15 4l.7 1.8L17.5 6.5l-1.8.7L15 9l-.7-1.8L12.5 6.5l1.8-.7zM19 11l.5 1.2 1.2.5-1.2.5L19 14.5l-.5-1.3-1.2-.5 1.2-.5z" />),
    layers: (<Path d="M12 3l9 5-9 5-9-5zM3 13l9 5 9-5" />),
    settings: (<><Circle cx="12" cy="12" r="3.2" /><Path d="M12 2.8v3M12 18.2v3M2.8 12h3M18.2 12h3M5.5 5.5l2.1 2.1M16.4 16.4l2.1 2.1M18.5 5.5l-2.1 2.1M7.6 16.4l-2.1 2.1" /></>),
    home: (<Path d="M4 11l8-7 8 7M6 9.5V20h12V9.5" />),
    id: (<><Rect x="3" y="5" width="18" height="14" rx="2" /><Circle cx="8" cy="11" r="2" /><Path d="M5.5 17c.6-1.7 4.4-1.7 5 0M14 9h4M14 13h4" /></>),
    book: (<Path d="M12 6c-2-1.5-5-2-8-2v14c3 0 6 .5 8 2 2-1.5 5-2 8-2V4c-3 0-6 .5-8 2zM12 6v14" />),
    barcode: (<Path d="M4 5v14M8 5v14M11 5v14M15 5v14M18 5v14M21 5v14" />),
    passport: (<><Rect x="5" y="3" width="14" height="18" rx="2" /><Circle cx="12" cy="10" r="3" /><Path d="M8.5 17h7" /></>),
    lock: (<><Rect x="5" y="10" width="14" height="10" rx="2" /><Path d="M8 10V7a4 4 0 0 1 8 0v3" /></>),
    merge: (<Path d="M7 4v6a4 4 0 0 0 4 4h6M14 10l4 4-4 4M7 20v-4" />),
    split: (<Path d="M12 3v18M5 7l-2 3 2 3M19 7l2 3-2 3" />),
    signature: (<Path d="M3 19c4-8 6-12 8-12 1.5 0-1 7 1 7 1.4 0 2-4 4-4 1.2 0 1 3 5 3M3 21h18" />),
    crop: (<Path d="M6 2v16h16M2 6h16v16" />),
    flip: (<Path d="M12 3v18M8 7L4 12l4 5M16 7l4 5-4 5" />),
    sliders: (<Path d="M5 7h9M18 7h1M5 12h3M12 12h7M5 17h11M20 17h-1M16 5v4M10 10v4M18 15v4" />),
    print: (<Path d="M7 8V3h10v5M7 17H4V8h16v9h-3M7 14h10v7H7z" />),
    archive: (<><Rect x="3" y="4" width="18" height="5" rx="1" /><Path d="M5 9v11h14V9M10 13h4" /></>),
    info: (<><Circle cx="12" cy="12" r="9" /><Path d="M12 11v6M12 7.5h.01" /></>),
    checkSquare: (<><Rect x="4" y="4" width="16" height="16" rx="3" /><Path d="M8 12.5l3 3 5-6" /></>),
    more: (<><Circle cx="12" cy="5" r="1.4" /><Circle cx="12" cy="12" r="1.4" /><Circle cx="12" cy="19" r="1.4" /></>),
    copy: (<><Rect x="9" y="9" width="11" height="11" rx="2" /><Path d="M5 15V6a2 2 0 0 1 2-2h9" /></>),
    user: (<><Circle cx="12" cy="8" r="4" /><Path d="M4 21c1.2-4 4.5-6 8-6s6.8 2 8 6" /></>),
    clock: (<><Circle cx="12" cy="12" r="9" /><Path d="M12 7v5l3.5 2" /></>),
    board: (<><Rect x="3" y="4" width="18" height="12" rx="2" /><Path d="M12 16v3M8 21l4-2 4 2M7 12l3-3 3 2 4-4" /></>),
    word: (<><Path d="M7 3h7l5 5v13H7z" /><Path d="M14 3v5h5M9.5 12l1.5 5 1.6-4 1.6 4 1.3-5" /></>),
    long: (<><Rect x="7" y="2.5" width="10" height="19" rx="2" /><Path d="M10 7h4M10 11h4M10 15h4" /></>),
    reorder: (<Path d="M8 5h12M8 12h12M8 19h12M4 5v.01M4 12v.01M4 19v.01" />),
    extract: (<><Path d="M7 3h7l5 5v13H7z" /><Path d="M12 17v-6M9.5 13.5L12 11l2.5 2.5" /></>),
    compress: (<Path d="M9 4H5a1 1 0 0 0-1 1v4M15 4h4a1 1 0 0 1 1 1v4M9 20H5a1 1 0 0 1-1-1v-4M15 20h4a1 1 0 0 0 1-1v-4M9 9l-4-4M15 9l4-4M9 15l-4 4M15 15l4 4" />),
    heart: (<Path d="M12 20.5S4 15.5 4 9.8A4.6 4.6 0 0 1 12 7a4.6 4.6 0 0 1 8 2.8c0 5.7-8 10.7-8 10.7z" />),
    refresh: (<><Path d="M20 12a8 8 0 1 1-2.3-5.6" /><Path d="M20 3v5h-5" /></>),
    shield: (<><Path d="M12 3l7 3v6c0 4.5-3 7.5-7 9-4-1.5-7-4.5-7-9V6z" /><Path d="M9 12l2 2 4-4" /></>),
    table: (<><Rect x="3" y="4" width="18" height="16" rx="2" /><Path d="M3 10h18M3 15h18M9 4v16M15 4v16" /></>),
    eye: (<><Path d="M2.5 12S6 5.5 12 5.5 21.5 12 21.5 12 18 18.5 12 18.5 2.5 12 2.5 12z" /><Circle cx="12" cy="12" r="3" /></>),
  };
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke={color} strokeWidth={sw} strokeLinecap="round" strokeLinejoin="round">
      {p[name] || p.file}
    </Svg>
  );
}

// خلفية تدرّج أنيقة من ألوان الثيم مع دوائر زخرفية ناعمة
function GradientBg({from, to, radius = 0}: {from: string; to: string; radius?: number}) {
  return (
    <Svg width="100%" height="100%" style={{position: 'absolute', top: 0, start: 0, width: '100%', height: '100%'}} preserveAspectRatio="none" viewBox="0 0 100 100">
      <Defs>
        <LinearGradient id="acsGrad" x1="0" y1="0" x2="1" y2="1">
          <Stop offset="0" stopColor={from} />
          <Stop offset="1" stopColor={to} />
        </LinearGradient>
      </Defs>
      <Rect x="0" y="0" width="100" height="100" rx={radius} fill="url(#acsGrad)" />
      <Circle cx="92" cy="6" r="26" fill="#FFFFFF" opacity={0.10} />
      <Circle cx="104" cy="26" r="18" fill="#FFFFFF" opacity={0.08} />
      <Circle cx="4" cy="96" r="20" fill="#000000" opacity={0.10} />
      <Circle cx="30" cy="-6" r="14" fill="#FFFFFF" opacity={0.07} />
    </Svg>
  );
}

const pad = (n: number) => String(n).padStart(2, '0');
function fmtDate(ts: number): string {
  const d = new Date(ts);
  return `${d.getFullYear()}/${pad(d.getMonth() + 1)}/${pad(d.getDate())} • ${pad(d.getHours())}:${pad(d.getMinutes())}`;
}
function autoTitle(): string {
  const d = new Date();
  return `مسح ${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

function Slider({label, value, min, max, onChange, color, textColor, subColor}: any) {
  const widthRef = useRef(1);
  const cfgRef = useRef({min, max, onChange});
  cfgRef.current = {min, max, onChange};
  const ratio = Math.max(0, Math.min(1, (value - min) / (max - min)));
  const responder = useRef(PanResponder.create({
    onStartShouldSetPanResponder: () => true,
    onMoveShouldSetPanResponder: () => true,
    onPanResponderTerminationRequest: () => false,
    onPanResponderGrant: e => {
      const {min: mn, max: mx, onChange: oc} = cfgRef.current;
      const w = Math.max(1, widthRef.current);
      const x = Math.max(0, Math.min(w, e.nativeEvent.locationX));
      oc(Math.round(mn + (x / w) * (mx - mn)));
    },
    onPanResponderMove: e => {
      const {min: mn, max: mx, onChange: oc} = cfgRef.current;
      const w = Math.max(1, widthRef.current);
      const x = Math.max(0, Math.min(w, e.nativeEvent.locationX));
      oc(Math.round(mn + (x / w) * (mx - mn)));
    },
  })).current;
  return (
    <View style={{marginBottom: 14}}>
      <View style={{flexDirection: 'row', justifyContent: 'space-between', marginBottom: 7}}>
        <Text style={{color: textColor, fontWeight: '800', fontSize: 13.5}}>{label}</Text>
        <Text style={{color: subColor, fontWeight: '800', fontSize: 13}}>{value}</Text>
      </View>
      <View
        {...responder.panHandlers}
        onLayout={e => { widthRef.current = Math.max(1, e.nativeEvent.layout.width); }}
        style={{height: 36, justifyContent: 'center', direction: 'ltr'}} hitSlop={{top: 8, bottom: 8}}>
        <View pointerEvents="none" style={{height: 6, borderRadius: 3, backgroundColor: '#D9E5E1', overflow: 'hidden'}}>
          <View style={{width: `${ratio * 100}%`, height: 6, backgroundColor: color}} />
        </View>
        <View pointerEvents="none" style={{
          position: 'absolute', left: `${ratio * 100}%`, marginLeft: -11,
          width: 22, height: 22, borderRadius: 11, backgroundColor: color,
          borderWidth: 3, borderColor: '#fff', elevation: 3,
        }} />
      </View>
    </View>
  );
}

function DrawingPad({strokes, setStrokes, color, bg}: any) {
  const [size, setSize] = useState({width: 1, height: 1});
  const sizeRef = useRef(size);
  sizeRef.current = size;
  const current = useRef<number[][]>([]);
  const responder = useRef(PanResponder.create({
    onStartShouldSetPanResponder: () => true,
    onMoveShouldSetPanResponder: () => true,
    onPanResponderGrant: e => {
      const point = [
        Math.max(0, Math.min(1, e.nativeEvent.locationX / Math.max(1, sizeRef.current.width))),
        Math.max(0, Math.min(1, e.nativeEvent.locationY / Math.max(1, sizeRef.current.height))),
      ];
      current.current = [point];
      setStrokes((prev: number[][][]) => [...prev, current.current]);
    },
    onPanResponderMove: e => {
      const point = [
        Math.max(0, Math.min(1, e.nativeEvent.locationX / Math.max(1, sizeRef.current.width))),
        Math.max(0, Math.min(1, e.nativeEvent.locationY / Math.max(1, sizeRef.current.height))),
      ];
      current.current = [...current.current, point];
      setStrokes((prev: number[][][]) => [...prev.slice(0, -1), current.current]);
    },
  })).current;
  return (
    <View
      {...responder.panHandlers}
      onLayout={e => setSize(e.nativeEvent.layout)}
      style={{height: 260, borderRadius: 18, backgroundColor: bg, overflow: 'hidden', borderWidth: 1, borderColor: '#D9E5E1'}}>
      <Svg width="100%" height="100%" viewBox={`0 0 ${size.width} ${size.height}`}>
        {strokes.map((stroke: number[][], i: number) => (
          <Polyline
            key={i}
            points={stroke.map(p => `${p[0] * size.width},${p[1] * size.height}`).join(' ')}
            fill="none" stroke={color} strokeWidth={4} strokeLinecap="round" strokeLinejoin="round" />
        ))}
      </Svg>
    </View>
  );
}


function CornerEditor({uri, corners, setCorners, color}: any) {
  const [size, setSize] = useState({width: 1, height: 1});
  const [imgAspect, setImgAspect] = useState(0.78);
  const [drag, setDrag] = useState(-1);
  const sizeRef = useRef(size);
  sizeRef.current = size;
  const cornersRef = useRef(corners);
  cornersRef.current = corners;
  const setRef = useRef(setCorners);
  setRef.current = setCorners;
  const dragRef = useRef(-1);
  const offsetRef = useRef([0, 0]);

  useEffect(() => {
    let alive = true;
    Image.getSize(uri, (w, h) => {
      if (alive && w > 0 && h > 0) setImgAspect(Math.max(0.45, Math.min(1.9, w / h)));
    }, () => {});
    return () => { alive = false; };
  }, [uri]);

  const clampCorner = (idx: number, x: number, y: number, all: number[][]) => {
    const gap = 0.06;
    let cx = Math.max(0, Math.min(1, x));
    let cy = Math.max(0, Math.min(1, y));
    // منع تقاطع الزوايا وانقلاب الشكل: كل زاوية تبقى في ربعها بالنسبة لجاراتها
    if (idx === 0) { cx = Math.min(cx, all[1][0] - gap, all[3][0] + 0.35); cy = Math.min(cy, all[3][1] - gap, all[1][1] + 0.35); }
    if (idx === 1) { cx = Math.max(cx, all[0][0] + gap, all[2][0] - 0.35); cy = Math.min(cy, all[2][1] - gap, all[0][1] + 0.35); }
    if (idx === 2) { cx = Math.max(cx, all[3][0] + gap, all[1][0] - 0.35); cy = Math.max(cy, all[1][1] + gap, all[3][1] - 0.35); }
    if (idx === 3) { cx = Math.min(cx, all[2][0] - gap, all[0][0] + 0.35); cy = Math.max(cy, all[0][1] + gap, all[2][1] - 0.35); }
    return [Math.max(0, Math.min(1, cx)), Math.max(0, Math.min(1, cy))];
  };

  const responder = useRef(PanResponder.create({
    onStartShouldSetPanResponder: () => true,
    onMoveShouldSetPanResponder: () => true,
    onPanResponderTerminationRequest: () => false,
    onPanResponderGrant: e => {
      const {width, height} = sizeRef.current;
      const tx = e.nativeEvent.locationX / Math.max(1, width);
      const ty = e.nativeEvent.locationY / Math.max(1, height);
      // أقرب زاوية لمنطقة اللمس الكبيرة حولها
      let best = -1; let bestDist = 1e9;
      cornersRef.current.forEach((c: number[], i: number) => {
        const dx = (c[0] - tx) * width; const dy = (c[1] - ty) * height;
        const d = dx * dx + dy * dy;
        if (d < bestDist) { bestDist = d; best = i; }
      });
      if (best < 0 || bestDist > 90 * 90) { dragRef.current = -1; return; }
      dragRef.current = best;
      // حفظ إزاحة الإصبع عن الزاوية حتى لا تقفز عند بدء السحب
      offsetRef.current = [cornersRef.current[best][0] - tx, cornersRef.current[best][1] - ty];
      setDrag(best);
    },
    onPanResponderMove: e => {
      const idx = dragRef.current;
      if (idx < 0) return;
      const {width, height} = sizeRef.current;
      const tx = e.nativeEvent.locationX / Math.max(1, width) + offsetRef.current[0];
      const ty = e.nativeEvent.locationY / Math.max(1, height) + offsetRef.current[1];
      setRef.current((prev: number[][]) => {
        const next = clampCorner(idx, tx, ty, prev);
        if (Math.abs(next[0] - prev[idx][0]) < 0.0004 && Math.abs(next[1] - prev[idx][1]) < 0.0004) return prev;
        return prev.map((c, i) => i === idx ? next : c);
      });
    },
    onPanResponderRelease: () => { dragRef.current = -1; setDrag(-1); },
    onPanResponderTerminate: () => { dragRef.current = -1; setDrag(-1); },
  })).current;

  const pts = corners.map((c: number[]) => `${c[0] * size.width},${c[1] * size.height}`).join(' ');
  const magLeft = drag >= 0 && corners[drag][0] > 0.5;
  return (
    <View>
      <View
        {...responder.panHandlers}
        onLayout={e => setSize({width: e.nativeEvent.layout.width, height: e.nativeEvent.layout.height})}
        style={{width: '100%', aspectRatio: imgAspect, maxHeight: 460, borderRadius: 16, overflow: 'hidden', backgroundColor: '#111', direction: 'ltr'}}>
        <View pointerEvents="none" style={{position: 'absolute', width: '100%', height: '100%'}}><Image source={{uri}} style={{width: '100%', height: '100%'}} resizeMode="stretch" /></View>
        <Svg pointerEvents="none" style={{position: 'absolute', width: '100%', height: '100%'}}>
          <Polyline points={pts + ' ' + pts.split(' ')[0]} fill="rgba(11,155,126,0.14)" stroke={color} strokeWidth={2.5} />
        </Svg>
        {corners.map((c: number[], i: number) => (
          <View key={i} pointerEvents="none"
            style={{position: 'absolute', left: c[0] * size.width - 26, top: c[1] * size.height - 26,
              width: 52, height: 52, borderRadius: 26, alignItems: 'center', justifyContent: 'center',
              backgroundColor: drag === i ? 'rgba(255,255,255,0.25)' : 'transparent'}}>
            <View style={{width: drag === i ? 26 : 22, height: drag === i ? 26 : 22, borderRadius: 13, backgroundColor: color,
              borderWidth: 3, borderColor: '#fff', elevation: 4}} />
          </View>
        ))}
      </View>
      {drag >= 0 ? (
        <View pointerEvents="none" style={{position: 'absolute', top: -8, left: magLeft ? 8 : undefined, right: magLeft ? undefined : 8, width: 110, height: 110,
          borderRadius: 55, overflow: 'hidden', borderWidth: 3, borderColor: color, backgroundColor: '#000', elevation: 8}}>
          <Image source={{uri}} resizeMode="stretch"
            style={{position: 'absolute', width: size.width * 2.4, height: size.height * 2.4,
              left: -corners[drag][0] * size.width * 2.4 + 55, top: -corners[drag][1] * size.height * 2.4 + 55}} />
          <View style={{position: 'absolute', left: 52, top: 52, width: 6, height: 6, borderRadius: 3, backgroundColor: color}} />
        </View>
      ) : null}
    </View>
  );
}

export default function App() {
  const systemScheme = useColorScheme();
  // فصل كامل: لون الثيم شيء، ووضع فاتح/ليلي/حسب الجهاز شيء آخر.
  // تغيير اللون لا يغيّر الوضع أبدًا، والافتراضي فاتح مثل تطبيقات المسح المألوفة.
  const [colorTheme, setColorTheme] = useState('green');
  const [appearance, setAppearance] = useState<'light' | 'dark' | 'system'>('light');
  const [ocrLang, setOcrLang] = useState('ara');
  const [aiMode, setAiMode] = useState('auto');
  const activeTheme = THEMES.find(x => x.key === colorTheme) || THEMES[0];
  const darkMode = appearance === 'dark' || (appearance === 'system' && systemScheme === 'dark');
  const t: Theme = darkMode ? activeTheme.palettes.dark : activeTheme.palettes.light;
  const toggleDark = () => setAppearance(darkMode ? 'light' : 'dark');
  const [docs, setDocs] = useState<Doc[]>([]);
  const [folders, setFolders] = useState<string[]>(DEFAULT_FOLDERS);
  const [screen, setScreen] = useState<Screen>('home');
  const [query, setQuery] = useState('');
  const [settingsQuery, setSettingsQuery] = useState('');
  const [folder, setFolder] = useState('الكل');
  const [sortNew, setSortNew] = useState(true);
  const [grid, setGrid] = useState(false);
  const [currentId, setCurrentId] = useState<string | null>(null);
  const [pageIdx, setPageIdx] = useState(0);
  const [busy, setBusy] = useState('');
  const [toast, setToast] = useState('');
  const [sheetDoc, setSheetDoc] = useState<Doc | null>(null);
  const [renameDoc, setRenameDoc] = useState<Doc | null>(null);
  const [renameText, setRenameText] = useState('');
  const [newFolder, setNewFolder] = useState('');
  const [ocrText, setOcrText] = useState<string | null>(null);
  // v4.10: optional visual-understanding pack (LFM2.5-VL-450M).
  const [vision, setVision] = useState<VisionStatus | null>(null);
  const [visionProgress, setVisionProgress] = useState<{downloaded: number; total: number; percent: number} | null>(null);
  const [visionSheetPath, setVisionSheetPath] = useState<string | null>(null);
  const [visionTask, setVisionTask] = useState<VisionTask>('understand');
  const [visionQuestion, setVisionQuestion] = useState('');
  const [visionResult, setVisionResult] = useState('');
  const [visionRunning, setVisionRunning] = useState(false);
  const [autoEnhance, setAutoEnhance] = useState(false);
  const [autoEnhanceScanned, setAutoEnhanceScanned] = useState(false);
  const [defaultPageSize, setDefaultPageSize] = useState('A4');
  const [pdfQuality, setPdfQuality] = useState('high');
  const [defaultWatermark, setDefaultWatermark] = useState('');
  const [pinHash, setPinHash] = useState('');
  const [hydrated, setHydrated] = useState(false);
  const [locked, setLocked] = useState(false);
  const [pinInput, setPinInput] = useState('');
  const [selectedIds, setSelectedIds] = useState<string[]>([]);
  const [exportDoc, setExportDoc] = useState<Doc | null>(null);
  const [exportFormat, setExportFormat] = useState('pdf');
  const [exportPageSize, setExportPageSize] = useState('A4');
  const [exportQuality, setExportQuality] = useState('high');
  const [exportOrientation, setExportOrientation] = useState('auto');
  const [docxImages, setDocxImages] = useState(true);
  // v4.8: searchable PDF (default on), PDF password, simple one-tap mode,
  // WebDAV sync + auto-save/Inbox folder, eSCL network scanner, OCR fix.
  const [searchablePdf, setSearchablePdf] = useState(true);
  const [exportSearchable, setExportSearchable] = useState(true);
  const [exportPassword, setExportPassword] = useState('');
  const [exportPassword2, setExportPassword2] = useState('');
  const [simpleMode, setSimpleMode] = useState(false);
  const [webDavAuto, setWebDavAuto] = useState(false);
  const [autoSaveFolder, setAutoSaveFolder] = useState(false);
  const [syncSheet, setSyncSheet] = useState<null | 'webdav' | 'folder' | 'escl'>(null);
  const [davUrl, setDavUrl] = useState('');
  const [davUser, setDavUser] = useState('');
  const [davPass, setDavPass] = useState('');
  const [davHasPass, setDavHasPass] = useState(false);
  const [davBusy, setDavBusy] = useState('');
  const [folderName, setFolderName] = useState('');
  const [inboxPending, setInboxPending] = useState(0);
  const [esclList, setEsclList] = useState<{name: string; baseUrl: string}[]>([]);
  const [esclHost, setEsclHost] = useState('');
  const [esclCaps, setEsclCaps] = useState<any | null>(null);
  const [esclSource, setEsclSource] = useState('Platen');
  const [esclDpi, setEsclDpi] = useState(300);
  const [esclColor, setEsclColor] = useState('RGB24');
  const [esclDuplex, setEsclDuplex] = useState(false);
  const [esclBusy, setEsclBusy] = useState('');
  const [ocrFixDoc, setOcrFixDoc] = useState<Doc | null>(null);
  const [ocrFixPage, setOcrFixPage] = useState(0);
  const [ocrFixData, setOcrFixData] = useState<(OcrPageData | null)[]>([]);
  const [ocrFixBusy, setOcrFixBusy] = useState('');
  const [wordEdit, setWordEdit] = useState<{page: number; index: number; text: string} | null>(null);
  const [barcodeResult, setBarcodeResult] = useState<any | null>(null);
  const [eraser, setEraser] = useState<null | {path: string; onDone: (p: string) => void}>(null);
  const [eraseRect, setEraseRect] = useState<number[] | null>(null);
  const [eraseBox, setEraseBox] = useState({w: 1, h: 1});
  const [eraseAspect, setEraseAspect] = useState(0.75);
  const [scanSheet, setScanSheet] = useState(false);
  const [batchFlow, setBatchFlow] = useState<{paths: string[]; paused: boolean} | null>(null);
  const batchStopRef = useRef(false);
  const batchPausedRef = useRef(false);
  const batchPathsRef = useRef<string[]>([]);
  const [scanModeSel, setScanModeSel] = useState('document');
  const [camMode, setCamMode] = useState<string>('document');
  const [camBatch, setCamBatch] = useState(false);
  // صفحات شاشة المراجعة بعد المسح/الاستيراد قبل الحفظ النهائي
  const [camPages, setCamPages] = useState<CamPage[]>([]);
  const [camSel, setCamSel] = useState(0);
  const [camBusy, setCamBusy] = useState(false);
  const camAppendRef = useRef<Doc | null>(null);
  const [camCrop, setCamCrop] = useState(false);
  const [reviewTitle, setReviewTitle] = useState('');
  const [reviewImported, setReviewImported] = useState(false);
  const [reviewAppendId, setReviewAppendId] = useState<string | null>(null);
  const [reviewAfter, setReviewAfter] = useState<ReviewAfter>(null);
  const [reviewFolder, setReviewFolder] = useState('شخصي');
  const [reviewFilter, setReviewFilter] = useState('original');
  const [applyAllFilters, setApplyAllFilters] = useState(false);
  const [showManagePages, setShowManagePages] = useState(false);
  const [showAddSheet, setShowAddSheet] = useState(false);
  const [drawTarget, setDrawTarget] = useState<'doc' | 'review'>('doc');
  const [toolTab, setToolTab] = useState('scan');
  const [favOnly, setFavOnly] = useState(false);
  const [shareDoc, setShareDoc] = useState<Doc | null>(null);
  const [shareQuality, setShareQuality] = useState('high');
  const [pickerTool, setPickerTool] = useState<string | null>(null);
  const [extractDoc, setExtractDoc] = useState<Doc | null>(null);
  const [extractSel, setExtractSel] = useState<number[]>([]);
  const [reorderDocId, setReorderDocId] = useState<string | null>(null);
  const [mergePicker, setMergePicker] = useState(false);
  const [idFlow, setIdFlow] = useState<{step: number; front: string | null; back: string | null} | null>(null);
  const [adjust, setAdjust] = useState({brightness: 0, contrast: 0, saturation: 0, sharpness: 25, temperature: 0});
  const [showAdjust, setShowAdjust] = useState(false);
  const [corners, setCorners] = useState<number[][]>([[0.04,0.04],[0.96,0.04],[0.96,0.96],[0.04,0.96]]);
  const [enhanceMode, setEnhanceMode] = useState('natural');
  const [enhanceStrength, setEnhanceStrength] = useState(60);
  const [enhancePreviewPath, setEnhancePreviewPath] = useState<string | null>(null);
  const [showEnhance, setShowEnhance] = useState(false);
  const [showBefore, setShowBefore] = useState(false);
  const [undoStack, setUndoStack] = useState<{docId: string; idx: number; path: string}[]>([]);
  const [showCrop, setShowCrop] = useState(false);
  const [drawMode, setDrawMode] = useState<'signature' | 'drawing' | null>(null);
  const [strokes, setStrokes] = useState<number[][][]>([]);
  const [watermarkText, setWatermarkText] = useState('');
  const [showWatermark, setShowWatermark] = useState(false);
  const [noteText, setNoteText] = useState('');
  const [updatePhase, setUpdatePhase] = useState<UpdatePhase | null>(null);
  const [updateInfo, setUpdateInfo] = useState<UpdateInfo | null>(null);
  const [updateProgress, setUpdateProgress] = useState({downloaded: 0, total: 0, percent: 0, speedBps: 0, etaSec: -1});
  const [updateError, setUpdateError] = useState('');
  const fade = useRef(new Animated.Value(0)).current;
  const fabScale = useRef(new Animated.Value(1)).current;

  const showToast = useCallback((msg: string) => {
    setToast(msg);
    setTimeout(() => setToast(''), 2600);
  }, []);

  const startUpdateDownload = useCallback(async (info: UpdateInfo) => {
    setUpdatePhase('downloading');
    setUpdateProgress({downloaded: 0, total: info.size || 0, percent: 0, speedBps: 0, etaSec: -1});
    try {
      await Linking.openURL(info.url); const r: string = 'installing';
      if (r === 'cancelled') { setUpdatePhase('available'); return; }
      if (r === 'needs-permission') {
        setUpdatePhase('error');
        setUpdateError('فعّل السماح بتثبيت التطبيقات من Advanced Cam Scan ثم اضغط إعادة المحاولة.');
        return;
      }
      setUpdatePhase('installing');
      setTimeout(() => setUpdatePhase(null), 2500);
    } catch (e: any) {
      setUpdatePhase('error');
      setUpdateError('تعذر تنزيل التحديث. تأكد من اتصال الإنترنت ثم أعد المحاولة.');
    }
  }, []);

  const checkForUpdates = useCallback(async (manual: boolean) => {
    try {
      if (manual) { setUpdatePhase('checking'); setUpdateError(''); }
      const res = await fetch(`https://api.github.com/repos/${UPDATE_REPO}/releases/latest`, {
        headers: {Accept: 'application/vnd.github+json'},
      });
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const rel: any = await res.json();
      const latest = String(rel.tag_name || '').replace(/^v/i, '');
      const asset = (rel.assets || []).find((a: any) => String(a.name || '').toLowerCase().endsWith('.apk'));
      if (latest && compareVersions(latest, APP_VERSION) > 0 && asset?.browser_download_url) {
        setUpdateInfo({
          version: latest,
          size: Number(asset.size) || 0,
          date: rel.published_at ? new Date(rel.published_at).toLocaleDateString('ar-EG', {year: 'numeric', month: 'long', day: 'numeric'}) : '',
          notes: cleanNotes(rel.body || ''),
          url: asset.browser_download_url,
          name: asset.name || 'AdvancedCamScan.apk',
        });
        setUpdatePhase('available');
      } else if (manual) {
        setUpdatePhase('uptodate');
      }
    } catch (e) {
      if (manual) {
        setUpdatePhase('error');
        setUpdateError('تعذر التحقق من التحديثات. تأكد من اتصال الإنترنت ثم أعد المحاولة.');
      }
    }
  }, []);

  useEffect(() => {
    const sub = DeviceEventEmitter.addListener('UpdateProgress', (e: any) => {
      setUpdateProgress({
        downloaded: Number(e?.downloaded) || 0,
        total: Number(e?.total) || 0,
        percent: Math.max(0, Math.min(100, Number(e?.percent) || 0)),
        speedBps: Number(e?.speedBps) || 0,
        etaSec: Number(e?.etaSec ?? -1),
      });
    });
    return () => sub.remove();
  }, []);

  const refreshVision = useCallback(async () => {
    const st = await visionStatus();
    if (st) setVision(st);
    return st;
  }, []);

  useEffect(() => {
    const sub = DeviceEventEmitter.addListener('VisionDownloadProgress', (e: any) => {
      setVisionProgress({
        downloaded: Number(e?.downloaded) || 0,
        total: Number(e?.total) || 0,
        percent: Math.max(0, Math.min(100, Number(e?.percent) || 0)),
      });
    });
    return () => sub.remove();
  }, []);

  useEffect(() => {
    if (screen === 'settings' || screen === 'about') { refreshVision(); }
  }, [screen, refreshVision]);

  const downloadVisionPack = useCallback(async () => {
    setVisionProgress({downloaded: vision?.downloadedBytes || 0, total: vision?.totalApproxBytes || 0, percent: 0});
    try {
      const st = await Native.visionDownload();
      setVision(st);
      showToast('اتنزّلت حزمة الفهم البصري واتحقق من بصمتها — فعّلها من المفتاح');
    } catch (e: any) {
      Alert.alert('تعذر تنزيل الحزمة', String(e?.message || e));
      refreshVision();
    } finally { setVisionProgress(null); }
  }, [vision, refreshVision, showToast]);

  const deleteVisionPack = useCallback(() => {
    Alert.alert('حذف حزمة الفهم البصري', 'سيتم حذف النموذج (حوالي 317MB) من الجهاز. تقدر تنزّله تاني أي وقت من الإعدادات.', [
      {text: 'إلغاء', style: 'cancel'},
      {text: 'حذف', style: 'destructive', onPress: async () => {
        await releaseVision();
        try { setVision(await Native.visionDelete()); showToast('اتحذفت حزمة الفهم البصري'); }
        catch (e: any) { Alert.alert('تعذر الحذف', String(e?.message || e)); }
      }},
    ]);
  }, [showToast]);

  const toggleVision = useCallback(async () => {
    if (!vision?.installed) { showToast('نزّل الحزمة الأول'); return; }
    try {
      const next = !vision.enabled;
      setVision(await Native.visionSetEnabled(next));
      if (!next) await releaseVision();
      showToast(next ? 'اتفعّل الفهم البصري الذكي' : 'اتوقف الفهم البصري الذكي');
    } catch (e: any) { Alert.alert('تعذر التفعيل', String(e?.message || e)); }
  }, [vision, showToast]);

  const openVision = useCallback(async (path: string) => {
    const st = await refreshVision();
    if (!st?.arm64) { Alert.alert('الفهم البصري الذكي', 'يحتاج معالج arm64 (64-بت) — جهازك الحالي غير مدعوم.'); return; }
    if (!st.installed || !st.enabled) {
      Alert.alert('الفهم البصري الذكي',
        !st.installed
          ? 'الحزمة الاختيارية (حوالي 317MB) لسه ما اتنزلتش. نزّلها مرة واحدة من الإعدادات وتشتغل بعدها أوفلاين بالكامل.'
          : 'فعّل «الفهم البصري الذكي» من الإعدادات الأول.',
        [{text: 'إلغاء', style: 'cancel'}, {text: 'الإعدادات', onPress: () => setScreen('settings')}]);
      return;
    }
    setVisionResult('');
    setVisionQuestion('');
    setVisionTask('understand');
    setVisionSheetPath(path);
  }, [refreshVision]);

  const runVision = useCallback(async () => {
    if (!visionSheetPath || visionRunning) return;
    setVisionRunning(true);
    setVisionResult('');
    let streamed = '';
    try {
      const text = await runVisionTask(visionSheetPath, visionTask, visionQuestion, tok => {
        streamed += tok;
        setVisionResult(streamed);
      });
      setVisionResult(text);
    } catch (e: any) {
      setVisionResult('');
      Alert.alert('تعذر الفهم البصري', String(e?.message || e));
    } finally { setVisionRunning(false); }
  }, [visionSheetPath, visionRunning, visionTask, visionQuestion]);

  useEffect(() => {
    const timer = setTimeout(() => { checkForUpdates(false); }, 2500);
    return () => clearTimeout(timer);
  }, [checkForUpdates]);

  useEffect(() => {
    (async () => {
      try {
        const raw = await AsyncStorage.getItem('advancedcamscan.state.v2') || await AsyncStorage.getItem('scanmaster.state.v1');
        if (raw) {
          const s = JSON.parse(raw);
          setDocs(s.docs || []);
          setFolders(s.folders?.length ? s.folders : DEFAULT_FOLDERS);
          // ترحيل من الإعداد القديم المدمج: اللون وحده لا يفعّل الليلي.
          if (s.colorTheme || s.appearance) {
            setColorTheme(THEMES.some(x => x.key === s.colorTheme) ? s.colorTheme : 'green');
            setAppearance(['light', 'dark', 'system'].includes(s.appearance) ? s.appearance : 'light');
          } else if (s.themeChoice === 'dark' || s.darkMode) {
            setColorTheme('green'); setAppearance('dark');
          } else if (s.themeChoice === 'amoled') {
            setColorTheme('amoled'); setAppearance('dark');
          } else {
            setColorTheme(THEMES.some(x => x.key === s.themeChoice) ? s.themeChoice : 'green');
            setAppearance('light');
          }
          setOcrLang(s.ocrLang || 'ara');
          const savedAiMode = ['auto', 'fast', 'balanced', 'max'].includes(s.aiMode) ? s.aiMode : 'auto';
          setAiMode(savedAiMode);
          Native.setAiMode?.(savedAiMode).catch(() => {});
          // v2.3 quality fix: aggressive auto-enhance was destroying scans.
          // Force it OFF once for existing users; they can re-enable the new
          // gentle version manually in Settings.
          if (s.qualityFixV23) {
            setAutoEnhance(s.autoEnhance === true);
            setAutoEnhanceScanned(s.autoEnhanceScanned === true);
          } else {
            setAutoEnhance(false);
            setAutoEnhanceScanned(false);
          }
          setDefaultPageSize(s.defaultPageSize || 'A4');
          setPdfQuality(s.pdfQuality || 'high');
          setDefaultWatermark(s.defaultWatermark || '');
          setSearchablePdf(s.searchablePdf !== false);
          setSimpleMode(s.simpleMode === true);
          setWebDavAuto(s.webDavAuto === true);
          setAutoSaveFolder(s.autoSaveFolder === true);
          setPinHash(s.pinHash || '');
          setLocked(!!s.pinHash);
        }
      } catch (e) {}
      setHydrated(true);
    })();
  }, []);

  useEffect(() => {
    if (!hydrated) return;
    AsyncStorage.setItem('advancedcamscan.state.v2', JSON.stringify({docs, folders, colorTheme, appearance, themeChoice: colorTheme, ocrLang, aiMode, autoEnhance, autoEnhanceScanned, defaultPageSize, pdfQuality, defaultWatermark, searchablePdf, simpleMode, webDavAuto, autoSaveFolder, pinHash, qualityFixV23: true})).catch(() => {});
  }, [hydrated, docs, folders, colorTheme, appearance, ocrLang, aiMode, autoEnhance, autoEnhanceScanned, defaultPageSize, pdfQuality, defaultWatermark, searchablePdf, simpleMode, webDavAuto, autoSaveFolder, pinHash]);

  useEffect(() => {
    // Soft partial fade only: resetting to full transparency on every
    // screen change read as a flicker/split when returning from the
    // native camera or review.
    fade.setValue(0.35);
    Animated.timing(fade, {toValue: 1, duration: 180, useNativeDriver: true}).start();
  }, [screen, fade]);

  const current = docs.find(d => d.id === currentId) || null;
  const visible = useMemo(() => {
    const q = query.trim();
    const list = docs.filter(d =>
      (folder === 'الكل' || d.folder === folder) &&
      (!favOnly || d.favorite) &&
      (q === '' || d.title.includes(q) ||
        (d.ocrPages || []).some(pg => pg && pg.text.includes(q))));
    return [...list].sort((a, b) => sortNew ? b.updatedAt - a.updatedAt : a.title.localeCompare(b.title, 'ar'));
  }, [docs, folder, query, sortNew, favOnly]);
  const totalPages = docs.reduce((n, d) => n + d.pages.length, 0);

  const enhanceAll = useCallback(async (paths: string[]) => {
    const out: string[] = [];
    for (const p of paths) {
      try { out.push(await Native.autoEnhance(p, 0.7)); } catch (e) { try { out.push(await Native.applyFilter(p, 'magic')); } catch (_) { out.push(p); } }
    }
    return out;
  }, []);

  // فك انحناء ذكي أوفلاين (UVDoc): عند أي فشل تبقى الصفحة الأصلية كما هي
  const dewarpPath = useCallback(async (path: string): Promise<string> => {
    try { return await Native.dewarpPage(path); } catch (e) { return path; }
  }, []);

  // كل مسح/استيراد جديد يمر أولًا بشاشة مراجعة (عنوان، فلاتر، إدارة صفحات) قبل الحفظ
  const beginReviewPages = useCallback((pages: CamPage[], imported: boolean,
      opts?: {title?: string; appendId?: string | null; after?: ReviewAfter}) => {
    if (!pages.length) return;
    setCamPages(pages.map(pg => ({...pg, basePath: pg.basePath || pg.path, filter: pg.filter || 'original'})));
    setCamSel(0);
    setReviewImported(imported);
    setReviewAppendId(opts?.appendId || null);
    setReviewAfter(opts?.after || null);
    setReviewFilter(pages[0]?.filter || 'original');
    setApplyAllFilters(false);
    const appendDoc = opts?.appendId ? docs.find(d => d.id === opts.appendId) : null;
    setReviewTitle(opts?.title || appendDoc?.title || autoTitle());
    setReviewFolder(appendDoc?.folder || (folder === 'الكل' ? 'شخصي' : folder));
    setScreen('review');
  }, [docs, folder]);

  const createDocFromPaths = useCallback(async (paths: string[], imported: boolean,
      opts?: {title?: string; after?: ReviewAfter}) => {
    if (!paths.length) return;
    beginReviewPages(paths.map(path => ({path, originalPath: path, corners: []})), imported, opts);
  }, [beginReviewPages]);

  const appendPaths = useCallback(async (doc: Doc, paths: string[], imported: boolean) => {
    setBusy(imported ? 'جارٍ تحسين الصور وإضافتها…' : 'جارٍ إضافة الصفحات…');
    try {
      const finalPaths = (imported ? autoEnhance : autoEnhanceScanned) ? await enhanceAll(paths) : paths;
      const stored: string[] = await Native.storePages(doc.id, finalPaths);
      setDocs(prev => prev.map(d => d.id === doc.id
        ? {...d, pages: [...d.pages, ...stored], updatedAt: Date.now()} : d));
      showToast(`أُضيفت ${stored.length} صفحة`);
    } catch (e: any) {
      Alert.alert('تعذر الإضافة', String(e?.message || e));
    } finally { setBusy(''); }
  }, [autoEnhance, autoEnhanceScanned, enhanceAll, showToast]);

  const doImport = useCallback(async (appendTo?: Doc) => {
    try {
      const paths: string[] = await Native.pickImages();
      if (!paths?.length) return;
      if (appendTo) {
        beginReviewPages(paths.map(path => ({path, originalPath: path, corners: []})), true, {appendId: appendTo.id});
      } else { await createDocFromPaths(paths, true); }
    } catch (e: any) { setBusy(''); Alert.alert('تعذر الاستيراد', String(e?.message || e)); }
  }, [beginReviewPages, createDocFromPaths]);

  const doScan = useCallback(async (appendTo?: Doc) => {
    Animated.sequence([
      Animated.timing(fabScale, {toValue: 0.9, duration: 90, useNativeDriver: true}),
      Animated.spring(fabScale, {toValue: 1, useNativeDriver: true}),
    ]).start();
    try {
      const paths: string[] = await Native.scanDocument();
      if (!paths?.length) return;
      if (appendTo) { await appendPaths(appendTo, paths, false); }
      else { await createDocFromPaths(paths, false); }
    } catch (e: any) {
      setBusy('');
      Alert.alert('الماسح الذكي غير متاح',
        'تعذر تشغيل ماسح ML Kit على هذا الجهاز (يحتاج خدمات Google Play محدثة). يمكنك استيراد صور من المعرض وسيتم تحسينها تلقائيًا.',
        [{text: 'استيراد من المعرض', onPress: () => doImport(appendTo)}, {text: 'إلغاء', style: 'cancel'}]);
    }
  }, [appendPaths, createDocFromPaths, doImport, fabScale]);


  // ---------- v4.8 helpers: searchable PDF / sync / OCR correction ----------
  const correctedJsonFor = useCallback((doc: Doc, pageIdxs?: number[]): string => {
    if (!doc.ocrPages || !doc.ocrPages.some(pg => pg && (pg.words?.length || pg.text))) return '';
    const idxs = pageIdxs || doc.pages.map((_, i) => i);
    const arr = idxs.map(i => {
      const pg = doc.ocrPages?.[i];
      return pg ? {text: pg.text || '', words: pg.words || []} : {text: '', words: []};
    });
    return JSON.stringify(arr);
  }, []);

  const makeDocPdf = useCallback(async (
    doc: Doc,
    opts?: {pages?: string[]; pageIdxs?: number[]; name?: string; pageSize?: string;
      quality?: string; orientation?: string; searchable?: boolean; password?: string},
  ): Promise<string> => {
    const pages = opts?.pages || doc.pages;
    const searchable = opts?.searchable ?? searchablePdf;
    if (Native.makeSearchablePdf) {
      return Native.makeSearchablePdf(
        pages, opts?.name || doc.title, opts?.pageSize || defaultPageSize,
        opts?.quality || pdfQuality, opts?.orientation || 'auto', 8,
        defaultWatermark, searchable, opts?.password || '',
        searchable ? correctedJsonFor(doc, opts?.pageIdxs) : '', ocrLang);
    }
    return Native.makePdfOptions(pages, opts?.name || doc.title,
      opts?.pageSize || defaultPageSize, opts?.quality || pdfQuality,
      opts?.orientation || 'auto', 8, defaultWatermark);
  }, [correctedJsonFor, defaultPageSize, defaultWatermark, ocrLang, pdfQuality, searchablePdf]);

  // After a document is saved: optional auto-save to the picked folder and
  // optional WebDAV upload of its searchable PDF. Failures never lose the
  // local document; they surface as a toast.
  const autoSyncDoc = useCallback(async (doc: Doc) => {
    if (!autoSaveFolder && !webDavAuto) return;
    try {
      const pdf = await makeDocPdf(doc);
      const notes: string[] = [];
      if (autoSaveFolder && Native.saveToFolder) {
        try {
          await Native.saveToFolder(pdf, `${doc.title}.pdf`, 'application/pdf');
          notes.push('حُفظ في مجلد الحفظ');
        } catch (e: any) { notes.push('تعذر الحفظ في المجلد'); }
      }
      if (webDavAuto && Native.webDavUpload) {
        try {
          await Native.webDavUpload(pdf, `${doc.title}.pdf`, 'application/pdf');
          notes.push('رُفع إلى WebDAV');
        } catch (e: any) { notes.push('تعذر رفع WebDAV'); }
      }
      if (notes.length) showToast(notes.join(' • '));
    } catch (e) { /* local doc already saved */ }
  }, [autoSaveFolder, makeDocPdf, showToast, webDavAuto]);

  const refreshSyncInfo = useCallback(async () => {
    try {
      if (Native.webDavInfo) {
        const info = JSON.parse(await Native.webDavInfo());
        setDavUrl(info.url || ''); setDavUser(info.user || '');
        setDavHasPass(!!info.hasPassword);
      }
    } catch (e) {}
    try {
      if (Native.folderInfo) {
        const info = JSON.parse(await Native.folderInfo());
        setFolderName(info.name || '');
        setInboxPending(Number(info.pending) || 0);
      }
    } catch (e) {}
  }, []);

  useEffect(() => { if (hydrated) refreshSyncInfo(); }, [hydrated, refreshSyncInfo]);

  const openOcrFix = useCallback(async (doc: Doc) => {
    setOcrFixDoc(doc);
    setOcrFixPage(0);
    const existing: (OcrPageData | null)[] = doc.pages.map((_, i) => doc.ocrPages?.[i] || null);
    setOcrFixData(existing);
    if (existing.every(pg => pg && pg.words?.length)) return;
    setOcrFixBusy('جارٍ استخراج النص كلمة كلمة…');
    try {
      const out = [...existing];
      for (let i = 0; i < doc.pages.length; i++) {
        if (out[i]?.words?.length) continue;
        const raw: string = await Native.ocrStructured(doc.pages[i], ocrLang);
        const parsed = JSON.parse(raw);
        const words: OcrWord[] = [];
        for (const line of parsed.lines || []) {
          for (const w of line.words || []) words.push(w);
        }
        out[i] = {text: parsed.text || '', words};
        setOcrFixData([...out]);
      }
    } catch (e: any) {
      Alert.alert('تعذر استخراج النص', String(e?.message || e));
    } finally { setOcrFixBusy(''); }
  }, [ocrLang]);

  const reOcrFixPage = useCallback(async () => {
    if (!ocrFixDoc) return;
    const i = ocrFixPage;
    setOcrFixBusy(`جارٍ إعادة OCR للصفحة ${i + 1}…`);
    try {
      const raw: string = await Native.ocrStructured(ocrFixDoc.pages[i], ocrLang);
      const parsed = JSON.parse(raw);
      const words: OcrWord[] = [];
      for (const line of parsed.lines || []) {
        for (const w of line.words || []) words.push(w);
      }
      setOcrFixData(prev => prev.map((pg, j) =>
        j === i ? {text: parsed.text || '', words} : pg));
      showToast('أُعيد استخراج نص الصفحة — راجع الكلمات الملونة');
    } catch (e: any) {
      Alert.alert('تعذر إعادة OCR', String(e?.message || e));
    } finally { setOcrFixBusy(''); }
  }, [ocrFixDoc, ocrFixPage, ocrLang, showToast]);

  const saveOcrFix = useCallback(() => {
    if (!ocrFixDoc) return;
    const pagesData = ocrFixData.map(pg => {
      if (!pg) return null;
      // Rebuild page text from the (possibly corrected) words in order,
      // grouping by vertical proximity so lines stay lines.
      const words = pg.words || [];
      if (!words.length) return {...pg, correctedAt: Date.now()};
      const lines: OcrWord[][] = [];
      for (const w of words) {
        const line = lines.find(l => Math.abs((l[0]?.y || 0) - w.y) < Math.max(0.012, w.h * 0.7));
        if (line) line.push(w); else lines.push([w]);
      }
      const text = lines.map(l => l.map(w => w.t).join(' ')).join('\n');
      return {text, words, correctedAt: Date.now()};
    });
    setDocs(prev => prev.map(d => d.id === ocrFixDoc.id
      ? {...d, ocrPages: pagesData, updatedAt: Date.now()} : d));
    setOcrFixDoc(null);
    showToast('حُفظ النص المصحح — هيظهر في TXT وWord وPDF القابل للبحث');
  }, [ocrFixData, ocrFixDoc, showToast]);

  const exportPdf = useCallback(async (doc: Doc) => {
    setBusy(searchablePdf ? 'جارٍ إنشاء PDF قابل للبحث…' : 'جارٍ إنشاء PDF…');
    try {
      const pdf: string = await makeDocPdf(doc);
      setBusy('');
      await Native.shareFile(pdf, 'application/pdf');
    } catch (e: any) { setBusy(''); Alert.alert('تعذر إنشاء PDF', String(e?.message || e)); }
  }, [makeDocPdf, searchablePdf]);


  const processModePaths = useCallback(async (paths: string[], mode: string) => {
    if (mode === 'id' && paths.length > 1) {
      const combined: string = await Native.combineImages(paths.slice(0, 2), 'idcard');
      return [combined];
    }
    if (mode === 'passport' && paths.length) {
      // صفحة جواز سفر 125×88 مم — حشو أبيض أنيق حول القص التلقائي
      try { return [await Native.padToAspect(paths[0], 125 / 88)]; } catch (e) { return paths; }
    }
    if (mode === 'book') {
      const out: string[] = [];
      for (const path of paths) {
        const parts: string[] = await Native.splitImage(path, 'vertical');
        // Arabic book spread: right page first. Each page is flattened
        // with the offline UVDoc dewarp model (original kept on failure).
        out.push(await dewarpPath(parts[1]), await dewarpPath(parts[0]));
      }
      return out;
    }
    return paths;
  }, [dewarpPath]);

  const doScanMode = useCallback(async (mode: string, appendTo?: Doc) => {
    try {
      const limit = mode === 'id' ? 2 : mode === 'passport' ? 1 : 100;
      const raw: string[] = Native.scanDocumentWithOptions
        ? await Native.scanDocumentWithOptions(mode, limit)
        : await Native.scanDocument();
      if (!raw?.length) return;
      const paths = await processModePaths(raw, mode);
      if (appendTo) {
        beginReviewPages(paths.map(path => ({path, originalPath: path, corners: []})), false, {appendId: appendTo.id});
      } else { await createDocFromPaths(paths, false); }
    } catch (e: any) {
      setBusy('');
      Alert.alert('الماسح الذكي غير متاح',
        'تعذر تشغيل ماسح ML Kit (يحتاج خدمات Google Play محدثة). يمكنك الاستيراد من المعرض وسيتم التحسين تلقائيًا.',
        [{text: 'استيراد من المعرض', onPress: () => doImport(appendTo)}, {text: 'إلغاء', style: 'cancel'}]);
    }
  }, [beginReviewPages, createDocFromPaths, doImport, processModePaths]);

  // Batch scan (CamScanner-style): capture page after page continuously.
  // The scanner reopens by itself after every page — no "add page" tap needed.
  // Cancelling inside the scanner, or tapping finish, saves everything captured.
  const startBatchScan = useCallback(async (appendTo?: Doc) => {
    setScanSheet(false);
    batchStopRef.current = false;
    batchPausedRef.current = false;
    batchPathsRef.current = [];
    setBatchFlow({paths: [], paused: false});
    try {
      while (!batchStopRef.current) {
        const raw: string[] = Native.scanDocumentWithOptions
          ? await Native.scanDocumentWithOptions('batch', 1)
          : await Native.scanDocument();
        if (!raw?.length) break; // user cancelled inside the scanner -> finish
        batchPathsRef.current = [...batchPathsRef.current, ...raw];
        setBatchFlow({paths: [...batchPathsRef.current], paused: batchPausedRef.current});
        if (batchStopRef.current) break;
        // Brief review window with thumbnails before the scanner reopens itself.
        const waitUntil = Date.now() + 2500;
        while (Date.now() < waitUntil && !batchStopRef.current && !batchPausedRef.current) {
          await new Promise(r => setTimeout(r, 200));
        }
        while (batchPausedRef.current && !batchStopRef.current) {
          await new Promise(r => setTimeout(r, 300));
        }
      }
    } catch (e: any) {
      if (!batchPathsRef.current.length) {
        setBatchFlow(null);
        Alert.alert('الماسح الذكي غير متاح',
          'تعذر تشغيل ماسح ML Kit (يحتاج خدمات Google Play محدثة). يمكنك الاستيراد من المعرض.',
          [{text: 'استيراد من المعرض', onPress: () => doImport(appendTo)}, {text: 'إلغاء', style: 'cancel'}]);
        return;
      }
    }
    const paths = batchPathsRef.current;
    setBatchFlow(null);
    batchPathsRef.current = [];
    if (!paths.length) return;
    if (appendTo) {
      beginReviewPages(paths.map(path => ({path, originalPath: path, corners: []})), false, {appendId: appendTo.id});
    } else { await createDocFromPaths(paths, false); }
  }, [beginReviewPages, createDocFromPaths, doImport]);

  const scanOneSide = useCallback(async (): Promise<string | null> => {
    try {
      const raw: string[] = Native.scanDocumentWithOptions
        ? await Native.scanDocumentWithOptions('id', 1)
        : await Native.scanDocument();
      return raw?.length ? raw[0] : null;
    } catch (e) { return null; }
  }, []);
  const startIdFlow = useCallback(() => { setScanSheet(false); setIdFlow({step: 1, front: null, back: null}); }, []);
  const saveIdFlow = useCallback(async () => {
    if (!idFlow?.front) return;
    setBusy('جارٍ ترتيب وجهي البطاقة في صفحة واحدة…');
    try {
      const parts = idFlow.back ? [idFlow.front, idFlow.back] : [idFlow.front];
      const combined: string = parts.length > 1
        ? await Native.combineImages(parts, 'idcard') : parts[0];
      setIdFlow(null);
      await createDocFromPaths([combined], false);
    } catch (e: any) { setBusy(''); Alert.alert('تعذر حفظ البطاقة', String(e?.message || e)); }
  }, [idFlow, createDocFromPaths]);

  const doImportMode = useCallback(async (mode: string) => {
    try {
      const raw: string[] = await Native.pickImages();
      if (!raw?.length) return;
      const paths = await processModePaths(raw, mode);
      await createDocFromPaths(paths, true);
    } catch (e: any) { setBusy(''); Alert.alert('تعذر الاستيراد', String(e?.message || e)); }
  }, [createDocFromPaths, processModePaths]);

  const doImportPdf = useCallback(async () => {
    try {
      const paths: string[] = await Native.pickPdf();
      if (paths?.length) await createDocFromPaths(paths, false);
    } catch (e: any) { setBusy(''); Alert.alert('تعذر استيراد PDF', String(e?.message || e)); }
  }, [createDocFromPaths]);

  const doBarcode = useCallback(async () => {
    try {
      const result = await Native.scanBarcode();
      if (result?.rawValue) setBarcodeResult(result);
    } catch (e: any) {
      Alert.alert('تعذر مسح الرمز', String(e?.message || e));
    }
  }, []);


  /* ---------- in-app camera (CamScanner-style) ---------- */
  const openCamera = useCallback(async (mode: string = 'document', appendTo?: Doc, batch = false,
      opts?: {preset?: string; after?: ReviewAfter; reviewReturn?: {kind: 'add' | 'retake'; index?: number}}) => {
    setScanSheet(false);
    if (Platform.OS === 'android') {
      const granted = await PermissionsAndroid.request(
        PermissionsAndroid.PERMISSIONS.CAMERA,
        {title: 'إذن الكاميرا', message: 'Advanced Cam Scan محتاج الكاميرا عشان يمسح المستندات',
         buttonPositive: 'سماح', buttonNegative: 'إلغاء'});
      if (granted !== PermissionsAndroid.RESULTS.GRANTED) {
        Alert.alert('إذن الكاميرا مرفوض', 'فعّل إذن الكاميرا من إعدادات التطبيق أو استورد صور من المعرض.',
          [{text: 'فتح الإعدادات', onPress: () => Linking.openSettings()},
           {text: 'استيراد من المعرض', onPress: () => doImport(appendTo)}, {text: 'إلغاء', style: 'cancel'}]);
        return;
      }
    }
    camAppendRef.current = appendTo || null;
    setCamMode(mode); setCamBatch(batch);
    try {
      const result = await Native.openScanner(mode, batch);
      if (result?.qr) { setBarcodeResult({rawValue: result.qr, displayValue: result.qr}); return; }
      const pages: CamPage[] = Array.isArray(result?.pages) ? result.pages : [];
      if (result?.action === 'tools') { setScreen('tools'); if (!pages.length) return; }
      if (result?.action === 'import_images' && !pages.length) { doImport(appendTo); return; }
      if (result?.action === 'import_files' && !pages.length) { doImportPdf(); return; }
      if (!pages.length) return;
      const finalMode = result?.mode || mode;
      let outPages: CamPage[] = pages;
      if (finalMode === 'book') {
        const split: CamPage[] = [];
        for (const pg of pages) {
          const parts: string[] = await Native.splitImage(pg.path, 'vertical');
          // كتاب عربي: الصفحة اليمنى أولًا، مع فك انحناء كل صفحة بنموذج UVDoc
          const right = await dewarpPath(parts[1]);
          const left = await dewarpPath(parts[0]);
          split.push({path: right, originalPath: right, corners: []},
                     {path: left, originalPath: left, corners: []});
        }
        outPages = split;
      } else if (finalMode === 'id' && pages.length > 1) {
        const combined: string = await Native.combineImages(pages.slice(0, 2).map(pg => pg.path), 'idcard');
        outPages = [{path: combined, originalPath: combined, corners: []}];
      } else if (finalMode === 'passport' && pages.length) {
        try {
          const padded: string = await Native.padToAspect(pages[0].path, 125 / 88);
          outPages = [{...pages[0], path: padded, basePath: padded, originalPath: padded, filter: 'original'}];
        } catch (e) {}
      }
      // أوضاع خاصة من صفحة الأدوات، بدوال Native الحالية فقط:
      // شرائح/سبورة = مسح مستند + تحسين صورة؛ طابع زمني = ختم التاريخ والوقت على الصفحة
      if (opts?.preset === 'slides') {
        const enhanced: CamPage[] = [];
        for (const pg of outPages) {
          try {
            const out: string = await Native.applyFilter(pg.path, 'photo');
            enhanced.push({...pg, path: out, basePath: out});
          } catch (e) { enhanced.push(pg); }
        }
        outPages = enhanced;
      } else if (opts?.preset === 'timestamp') {
        const stamp = fmtDate(Date.now());
        const stamped: CamPage[] = [];
        for (const pg of outPages) {
          try {
            const out: string = await Native.annotateImage(pg.path, '', '', '', stamp);
            stamped.push({...pg, path: out, basePath: out});
          } catch (e) { stamped.push(pg); }
        }
        outPages = stamped;
      }
      if (opts?.reviewReturn?.kind === 'add') {
        setCamPages(prev => {
          const next = [...prev, ...outPages.map(pg => ({...pg, basePath: pg.path, filter: 'original'}))];
          setCamSel(next.length - outPages.length);
          return next;
        });
        setScreen('review');
      } else if (opts?.reviewReturn?.kind === 'retake') {
        const idx = opts.reviewReturn.index ?? 0;
        setCamPages(prev => {
          const next = [...prev];
          next.splice(idx, 1, ...outPages.map(pg => ({...pg, basePath: pg.path, filter: 'original'})));
          return next;
        });
        setCamSel(idx);
        setScreen('review');
      } else {
        beginReviewPages(outPages, false,
          {appendId: camAppendRef.current?.id || null, after: opts?.after || null});
      }
    } catch (e: any) {
      Alert.alert('تعذر فتح الكاميرا', String(e?.message || e));
    }
  }, [beginReviewPages, doImport, dewarpPath]);



  // وضع مسح بسيط بلمسة واحدة: افتح، صوّر، احفظ PDF قابلًا للبحث —
  // بدون شاشة مراجعة، والواجهة الكاملة تفضل موجودة زي ما هي.
  const simpleScan = useCallback(async () => {
    if (Platform.OS === 'android') {
      const granted = await PermissionsAndroid.request(
        PermissionsAndroid.PERMISSIONS.CAMERA,
        {title: 'إذن الكاميرا', message: 'Advanced Cam Scan محتاج الكاميرا عشان يمسح المستندات',
         buttonPositive: 'سماح', buttonNegative: 'إلغاء'});
      if (granted !== PermissionsAndroid.RESULTS.GRANTED) {
        Alert.alert('إذن الكاميرا مرفوض', 'فعّل إذن الكاميرا من إعدادات التطبيق.');
        return;
      }
    }
    try {
      const result = await Native.openScanner('document', false);
      const pages: CamPage[] = Array.isArray(result?.pages) ? result.pages : [];
      if (!pages.length) return;
      setBusy('جارٍ الحفظ وإنشاء PDF قابل للبحث…');
      const id = `doc_${Date.now()}`;
      const stored: string[] = await Native.storePages(id, pages.map(pg => pg.path));
      const storedOrig: string[] = await Native.storePages(id, pages.map(pg => pg.originalPath || pg.path));
      const doc: Doc = {
        id, title: autoTitle(), folder: 'شخصي',
        createdAt: Date.now(), updatedAt: Date.now(), pages: stored, favorite: false,
        pageMeta: pages.map((pg, i) => ({original: storedOrig[i], corners: pg.corners || [], filter: pg.filter || 'original'})),
      };
      setDocs(prev => [doc, ...prev]);
      const pdf = await makeDocPdf(doc, {searchable: true});
      setBusy('');
      autoSyncDoc(doc);
      showToast(`اتحفظ «${doc.title}» — PDF قابل للبحث جاهز`);
      await Native.shareFile(pdf, 'application/pdf');
    } catch (e: any) {
      setBusy('');
      Alert.alert('تعذر المسح البسيط', String(e?.message || e));
    }
  }, [autoSyncDoc, makeDocPdf, showToast]);

  // ---------- WebDAV / folder / eSCL actions ----------
  const davSaveAndMaybeTest = async (test: boolean) => {
    if (!davUrl.trim()) { showToast('اكتب رابط WebDAV الأول'); return; }
    setDavBusy(test ? 'جارٍ اختبار الاتصال…' : 'جارٍ الحفظ…');
    try {
      if (test) {
        const msg: string = await Native.webDavTest(davUrl.trim(), davUser.trim(), davPass);
        await Native.webDavSave(davUrl.trim(), davUser.trim(), davPass);
        setDavPass(''); setDavHasPass(true);
        Alert.alert('WebDAV', msg + '\nاتحفظت الإعدادات، وكلمة المرور متخزنة مشفرة على الجهاز.');
      } else {
        await Native.webDavSave(davUrl.trim(), davUser.trim(), davPass);
        if (davPass) setDavHasPass(true);
        setDavPass('');
        showToast('اتحفظت إعدادات WebDAV');
      }
    } catch (e: any) {
      Alert.alert('WebDAV', String(e?.message || e));
    } finally { setDavBusy(''); }
  };

  const davUploadDoc = async (doc: Doc) => {
    setBusy('جارٍ إنشاء PDF والرفع إلى WebDAV…');
    try {
      const pdf = await makeDocPdf(doc);
      await Native.webDavUpload(pdf, `${doc.title}.pdf`, 'application/pdf');
      showToast('رُفع المستند إلى WebDAV');
    } catch (e: any) {
      Alert.alert('تعذر رفع WebDAV', String(e?.message || e));
    } finally { setBusy(''); }
  };

  const pickSaveFolder = async () => {
    try {
      const result = await Native.pickFolder();
      if (result?.name) {
        setFolderName(result.name);
        showToast(`مجلد الحفظ/Inbox: ${result.name}`);
        refreshSyncInfo();
      }
    } catch (e: any) {
      Alert.alert('تعذر اختيار المجلد', String(e?.message || e));
    }
  };

  const importFromInbox = async () => {
    setBusy('جارٍ فحص مجلد Inbox واستيراد الجديد…');
    try {
      const raw: string = await Native.importInbox();
      const items: {title: string; pages: string[]}[] = JSON.parse(raw || '[]');
      if (!items.length) {
        showToast('مفيش ملفات جديدة في Inbox');
        return;
      }
      const newDocs: Doc[] = [];
      for (const item of items) {
        const id = `doc_${Date.now()}_${newDocs.length}`;
        const stored: string[] = await Native.storePages(id, item.pages);
        newDocs.push({
          id, title: item.title || autoTitle(), folder: 'شخصي',
          createdAt: Date.now(), updatedAt: Date.now(), pages: stored, favorite: false,
        });
      }
      setDocs(prev => [...newDocs, ...prev]);
      showToast(`استُورد ${newDocs.length} مستند من Inbox`);
      refreshSyncInfo();
    } catch (e: any) {
      Alert.alert('تعذر استيراد Inbox', String(e?.message || e));
    } finally { setBusy(''); }
  };

  const esclDiscoverRun = async () => {
    setEsclBusy('جارٍ البحث عن سكانرات eSCL/AirScan على الشبكة…');
    try {
      const raw: string = await Native.esclDiscover();
      const list = JSON.parse(raw || '[]');
      setEsclList(list);
      if (!list.length) {
        showToast('مش لاقي سكانر شبكي — تأكد إنه على نفس الواي فاي، أو اكتب عنوانه يدويًا');
      }
    } catch (e: any) {
      Alert.alert('السكانر الشبكي', String(e?.message || e));
    } finally { setEsclBusy(''); }
  };

  const esclConnect = async (baseOrHost: string) => {
    if (!baseOrHost.trim()) { showToast('اكتب عنوان السكانر أو اختر من الاكتشاف'); return; }
    setEsclBusy('جارٍ قراءة قدرات السكانر…');
    try {
      const caps = JSON.parse(await Native.esclCapabilities(baseOrHost.trim()));
      setEsclCaps(caps);
      setEsclSource(caps.feeder && !caps.platen ? 'Feeder' : 'Platen');
      const dpis: number[] = caps.resolutions || [300];
      setEsclDpi(dpis.includes(300) ? 300 : dpis[Math.floor(dpis.length / 2)] || 300);
      const modes: string[] = caps.colorModes || ['RGB24'];
      setEsclColor(modes.includes('RGB24') ? 'RGB24' : modes[0]);
      setEsclDuplex(false);
      showToast(caps.makeModel ? `اتصلت بـ ${caps.makeModel}` : 'اتصلت بالسكانر');
    } catch (e: any) {
      setEsclCaps(null);
      Alert.alert('السكانر الشبكي', String(e?.message || e));
    } finally { setEsclBusy(''); }
  };

  const esclScanRun = async () => {
    if (!esclCaps?.baseUrl) return;
    setEsclBusy('جارٍ المسح من السكانر الشبكي…');
    try {
      const paths: string[] = await Native.esclScan(
        esclCaps.baseUrl, esclSource, esclDpi, esclColor, esclDuplex);
      setSyncSheet(null);
      if (paths?.length) {
        await createDocFromPaths(paths, false);
        showToast(`وصلت ${paths.length} صفحة من السكانر الشبكي`);
      }
    } catch (e: any) {
      Alert.alert('تعذر المسح الشبكي', String(e?.message || e));
    } finally { setEsclBusy(''); }
  };

  const duplicateDoc = useCallback(async (doc: Doc) => {
    setBusy('جارٍ نسخ المستند…');
    try {
      const id = `doc_${Date.now()}`;
      const stored: string[] = await Native.storePages(id, doc.pages);
      const copy: Doc = {...doc, id, title: `${doc.title} - نسخة`, pages: stored,
        createdAt: Date.now(), updatedAt: Date.now()};
      setDocs(prev => [copy, ...prev]);
      showToast('تم نسخ المستند');
    } catch (e: any) { Alert.alert('تعذر النسخ', String(e?.message || e)); }
    finally { setBusy(''); }
  }, [showToast]);

  const mergeSelected = useCallback(async () => {
    const chosen = docs.filter(d => selectedIds.includes(d.id));
    if (chosen.length < 2) { showToast('اختر مستندين على الأقل للدمج'); return; }
    setBusy('جارٍ دمج المستندات…');
    try {
      const id = `doc_${Date.now()}`;
      const allPages = chosen.flatMap(d => d.pages);
      const stored: string[] = await Native.storePages(id, allPages);
      const merged: Doc = {
        id, title: `مستند مدمج ${new Date().toLocaleDateString('ar-EG')}`,
        folder: chosen[0].folder, createdAt: Date.now(), updatedAt: Date.now(),
        pages: stored, favorite: chosen.some(d => d.favorite),
      };
      setDocs(prev => [merged, ...prev]);
      setSelectedIds([]);
      setCurrentId(id); setPageIdx(0); setScreen('doc');
      showToast(`تم دمج ${chosen.length} مستندات في ${stored.length} صفحة`);
    } catch (e: any) { Alert.alert('تعذر الدمج', String(e?.message || e)); }
    finally { setBusy(''); }
  }, [docs, selectedIds, showToast]);

  const splitDocAt = useCallback(async (doc: Doc, index: number) => {
    if (index <= 0 || index >= doc.pages.length) { showToast('اختر صفحة وسطية للتقسيم'); return; }
    setBusy('جارٍ تقسيم المستند…');
    try {
      const id = `doc_${Date.now()}`;
      const stored: string[] = await Native.storePages(id, doc.pages.slice(index));
      const second: Doc = {...doc, id, title: `${doc.title} - جزء 2`, pages: stored,
        createdAt: Date.now(), updatedAt: Date.now()};
      setDocs(prev => [second, ...prev.map(d => d.id === doc.id
        ? {...d, pages: d.pages.slice(0, index), updatedAt: Date.now()} : d)]);
      setScreen('home');
      showToast('تم تقسيم المستند إلى جزأين');
    } catch (e: any) { Alert.alert('تعذر التقسيم', String(e?.message || e)); }
    finally { setBusy(''); }
  }, [showToast]);

  const movePage = useCallback((doc: Doc, index: number, delta: number) => {
    const target = index + delta;
    if (target < 0 || target >= doc.pages.length) return;
    const pages = [...doc.pages];
    const [item] = pages.splice(index, 1);
    pages.splice(target, 0, item);
    updateDoc(doc.id, {pages});
    setPageIdx(target);
  }, []);

  const getOcrBundle = useCallback(async (doc: Doc) => {
    setBusy('جارٍ استخراج نص كل الصفحات…');
    try {
      const corrected = doc.ocrPages || [];
      const needIdx = doc.pages.map((_, i) => i)
        .filter(i => !(corrected[i]?.text || '').trim());
      const fresh: Record<number, string> = {};
      if (needIdx.length) {
        const texts: string[] = await Native.ocrAll(needIdx.map(i => doc.pages[i]), ocrLang);
        needIdx.forEach((pageIdx, k) => { fresh[pageIdx] = texts[k] || ''; });
      }
      return doc.pages.map((_, i) =>
        `---\n${(corrected[i]?.text || '').trim() || fresh[i] || ''}`).join('\n');
    } finally { setBusy(''); }
  }, [ocrLang]);


  const exportTableExcel = useCallback(async (doc: Doc) => {
    setBusy('جارٍ استخراج الجدول إلى Excel…');
    try {
      for (let i = 0; i < doc.pages.length; i++) {
        const raw: string = await Native.extractTableToExcel(doc.pages[i], ocrLang, doc.title);
        const r = JSON.parse(raw);
        if (r.found && r.xlsxPath) {
          setBusy('');
          showToast(`وجدنا جدول ${r.rows}×${r.cols} في صفحة ${i + 1}`);
          await Native.shareFile(r.xlsxPath, 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet');
          return;
        }
      }
      setBusy('');
      Alert.alert('استخراج جدول', 'لم نجد جدولًا واضحًا في صفحات المستند. جرّب صفحة جدول محددة الحواف ومستقيمة.');
    } catch (e: any) { setBusy(''); Alert.alert('تعذر استخراج الجدول', String(e?.message || e)); }
  }, [ocrLang, showToast]);

  const readDocMrz = useCallback(async (doc: Doc) => {
    setBusy('جارٍ قراءة MRZ الباسبور/البطاقة…');
    try {
      let best: any = null;
      for (const page of doc.pages) {
        const r = JSON.parse(await Native.readMrz(page));
        if (r.found && (!best || r.score > best.score)) best = r;
        if (best?.valid) break;
      }
      setBusy('');
      if (!best?.found) {
        Alert.alert('قراءة MRZ', 'لم نجد أسطر MRZ واضحة. صوّر صفحة بيانات الباسبور أو ظهر البطاقة مستوية وبدون لمعة.');
        return;
      }
      const lines = [
        `النوع: ${best.format} ${best.documentType || ''}`,
        best.surname || best.givenNames ? `الاسم: ${best.givenNames || ''} ${best.surname || ''}` : '',
        best.documentNumber ? `رقم المستند: ${best.documentNumber}` : '',
        best.nationality ? `الجنسية: ${best.nationality}` : '',
        best.dateOfBirthIso ? `الميلاد: ${best.dateOfBirthIso}` : '',
        best.sex ? `الجنس: ${best.sex}` : '',
        best.expiryDateIso ? `الانتهاء: ${best.expiryDateIso}` : '',
        best.valid ? '✅ أرقام التحقق سليمة' : '⚠️ أرقام التحقق غير مكتملة — راجع البيانات بنفسك',
      ].filter(Boolean).join('\n');
      Alert.alert('بيانات MRZ (على الجهاز فقط)', lines, [
        {text: 'نسخ', onPress: () => Native.setClipboard(lines).catch(() => {})},
        {text: 'تمام'},
      ]);
    } catch (e: any) { setBusy(''); Alert.alert('تعذرت قراءة MRZ', String(e?.message || e)); }
  }, []);

  const performExport = useCallback(async (action: 'share' | 'save' | 'print') => {
    const doc = exportDoc;
    if (!doc) return;
    if ((exportFormat === 'pdf' || exportFormat === 'zip') && exportPassword) {
      if (exportPassword.length < 4) {
        Alert.alert('كلمة مرور PDF', 'اكتب كلمة مرور من 4 أحرف على الأقل، أو اتركها فارغة بدون قفل.');
        return;
      }
      if (exportPassword !== exportPassword2) {
        Alert.alert('كلمة مرور PDF', 'كلمة المرور وتأكيدها مش متطابقين.');
        return;
      }
      if (action === 'print') {
        Alert.alert('طباعة PDF مقفل', 'الطباعة المباشرة لا تعمل مع PDF مقفل بكلمة مرور. شاركه أو احفظه وافتحه بقارئ خارجي.');
        return;
      }
    }
    setBusy(exportSearchable && (exportFormat === 'pdf' || exportFormat === 'zip')
      ? 'جارٍ تجهيز PDF قابل للبحث…' : 'جارٍ تجهيز ملف التصدير…');
    try {
      let file = '';
      let mime = 'application/octet-stream';
      let fileName = doc.title;
      const qualityNum = exportQuality === 'small' ? 68 : exportQuality === 'medium' ? 82 : 94;
      if (exportFormat === 'pdf') {
        file = await makeDocPdf(doc, {
          pageSize: exportPageSize, quality: exportQuality,
          orientation: exportOrientation, searchable: exportSearchable,
          password: exportPassword,
        });
        mime = 'application/pdf'; fileName = `${doc.title}.pdf`;
      } else if (['jpg', 'png', 'webp'].includes(exportFormat)) {
        const files: string[] = await Native.exportImages(doc.pages, exportFormat, qualityNum, doc.title);
        mime = exportFormat === 'jpg' ? 'image/jpeg' : `image/${exportFormat}`;
        if (action === 'share') {
          setBusy(''); setExportDoc(null);
          await Native.shareFiles(files, mime);
          return;
        }
        if (files.length === 1) {
          file = files[0]; fileName = `${doc.title}.${exportFormat}`;
        } else {
          const names = files.map((_, i) => `${doc.title}_${i + 1}.${exportFormat}`);
          file = await Native.createZip(files, names, doc.title);
          mime = 'application/zip'; fileName = `${doc.title}.zip`;
        }
      } else if (exportFormat === 'xlsx') {
        let found: any = null;
        for (let i = 0; i < doc.pages.length && !found; i++) {
          const r = JSON.parse(await Native.extractTableToExcel(doc.pages[i], ocrLang, doc.title));
          if (r.found && r.xlsxPath) found = r;
        }
        if (!found) throw new Error('لم نجد جدولًا واضحًا في صفحات المستند');
        file = found.xlsxPath;
        mime = 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet';
        fileName = `${doc.title}.xlsx`;
      } else if (exportFormat === 'txt' || exportFormat === 'docx') {
        const text = await getOcrBundle(doc);
        file = await Native.createTextExport(
          doc.title, doc.title, text, exportFormat, doc.pages,
          exportFormat === 'docx' && docxImages);
        mime = exportFormat === 'docx'
          ? 'application/vnd.openxmlformats-officedocument.wordprocessingml.document'
          : 'text/plain';
        fileName = `${doc.title}.${exportFormat}`;
      } else if (exportFormat === 'zip') {
        const images: string[] = await Native.exportImages(doc.pages, 'jpg', qualityNum, doc.title);
        const pdf: string = await makeDocPdf(doc, {
          pageSize: exportPageSize, quality: exportQuality,
          orientation: exportOrientation, searchable: exportSearchable,
          password: exportPassword,
        });
        const text = await getOcrBundle(doc);
        const txt: string = await Native.createTextExport(doc.title, doc.title, text, 'txt', [], false);
        const docx: string = await Native.createTextExport(
          doc.title, doc.title, text, 'docx', doc.pages, docxImages);
        const files = [pdf, txt, docx, ...images];
        const names = [
          `${doc.title}.pdf`, `${doc.title}.txt`, `${doc.title}.docx`,
          ...images.map((_, i) => `pages/${doc.title}_${i + 1}.jpg`),
        ];
        file = await Native.createZip(files, names, doc.title);
        mime = 'application/zip'; fileName = `${doc.title}.zip`;
      }
      setBusy('');
      setExportDoc(null);
      if (action === 'print') {
        if (exportFormat !== 'pdf') { Alert.alert('الطباعة', 'اختر PDF للطباعة المباشرة.'); return; }
        await Native.printPdf(file, fileName);
      } else if (action === 'save') {
        await Native.saveToDownloads(file, mime, fileName);
        showToast('حُفظ في التنزيلات / AdvancedCamScan');
      } else {
        await Native.shareFile(file, mime);
      }
    } catch (e: any) {
      setBusy('');
      Alert.alert('تعذر التصدير', String(e?.message || e));
    }
  }, [docxImages, exportDoc, exportFormat, exportOrientation, exportPageSize,
      exportPassword, exportPassword2, exportQuality, exportSearchable,
      getOcrBundle, makeDocPdf, ocrLang, showToast]);


  const deleteDoc = useCallback((doc: Doc) => {
    Alert.alert('حذف المستند', `سيتم حذف «${doc.title}» نهائيًا.`, [
      {text: 'إلغاء', style: 'cancel'},
      {text: 'حذف', style: 'destructive', onPress: async () => {
        await Native.deleteDoc(doc.id).catch(() => {});
        setDocs(prev => prev.filter(d => d.id !== doc.id));
        setSheetDoc(null); setScreen('home'); showToast('تم حذف المستند');
      }},
    ]);
  }, [showToast]);

  const updateDoc = useCallback((id: string, patch: Partial<Doc>) => {
    setDocs(prev => prev.map(d => d.id === id ? {...d, ...patch, updatedAt: Date.now()} : d));
  }, []);


  /* ---------- شاشة المراجعة بعد المسح ---------- */
  const applyReviewFilterTo = async (pg: CamPage, key: string): Promise<CamPage> => {
    const base = pg.basePath || pg.path;
    if (key === 'original') return {...pg, path: base, filter: 'original'};
    let out: string;
    if (key === 'lighten') out = await Native.adjustImage(base, 30, 4, 0, 10, 0);
    else if (key === 'noshadow') out = await Native.applyFilter(base, 'noshadow');
    else out = await Native.applyFilter(base, key);
    return {...pg, path: out, filter: key};
  };
  useEffect(() => {
    const f = camPages[camSel]?.filter;
    if (f) setReviewFilter(f);
  }, [camSel]); // eslint-disable-line react-hooks/exhaustive-deps
  const applyReviewFilter = async (key: string) => {
    if (!camPages.length || camBusy) return;
    setCamBusy(true);
    try {
      // Atomic (v4.10): compute every result first; page fields and
      // the selected-filter state change only after full success, so
      // a failure never leaves a half-filtered page or a lying UI.
      if (applyAllFilters) {
        const next: CamPage[] = [];
        for (const pg of camPages) next.push(await applyReviewFilterTo(pg, key));
        setCamPages(next);
        setReviewFilter(key);
        showToast(`طُبّق الفلتر على كل الصفحات (${next.length})`);
      } else {
        const updated = await applyReviewFilterTo(camPages[camSel], key);
        setCamPages(prev => prev.map((pg, i) => i === camSel ? updated : pg));
        setReviewFilter(key);
      }
    } catch (e: any) { Alert.alert('تعذر تطبيق الفلتر — الصفحة كما هي', String(e?.message || e)); }
    finally { setCamBusy(false); }
  };
  const rotateReviewPage = async () => {
    const pg = camPages[camSel];
    if (!pg || camBusy) return;
    setCamBusy(true);
    try {
      const base: string = await Native.rotate(pg.basePath || pg.path, 90);
      const updated = await applyReviewFilterTo({...pg, basePath: base}, pg.filter || 'original');
      setCamPages(prev => prev.map((x, i) => i === camSel ? updated : x));
    } catch (e: any) { Alert.alert('تعذر التدوير', String(e?.message || e)); }
    finally { setCamBusy(false); }
  };
  const deleteReviewPage = (idx: number) => {
    const next = camPages.filter((_, i) => i !== idx);
    setCamPages(next);
    setCamSel(Math.max(0, Math.min(idx, next.length - 1)));
    if (!next.length) { setScreen('home'); showToast('حُذفت كل الصفحات'); }
  };
  const moveReviewPage = (idx: number, delta: number) => {
    const target = idx + delta;
    if (target < 0 || target >= camPages.length) return;
    const next = [...camPages];
    const [item] = next.splice(idx, 1);
    next.splice(target, 0, item);
    setCamPages(next);
    setCamSel(target);
  };
  const ocrReviewPage = async () => {
    const pg = camPages[camSel];
    if (!pg) return;
    setBusy('جارٍ استخراج النص…');
    try {
      const text: string = await Native.ocr(pg.path, ocrLang);
      setBusy('');
      setOcrText(text?.trim() ? text : 'لم يُعثر على نص واضح في هذه الصفحة.');
    } catch (e: any) { setBusy(''); Alert.alert('تعذر استخراج النص', String(e?.message || e)); }
  };
  const importToReview = async (kind: 'images' | 'pdf') => {
    setShowAddSheet(false);
    try {
      const paths: string[] = kind === 'pdf' ? await Native.pickPdf() : await Native.pickImages();
      if (!paths?.length) return;
      setCamPages(prev => {
        const next = [...prev, ...paths.map(path => ({path, originalPath: path, corners: [], basePath: path, filter: 'original'}))];
        setCamSel(prev.length);
        return next;
      });
      setScreen('review');
    } catch (e: any) { Alert.alert('تعذر الاستيراد', String(e?.message || e)); }
  };
  const discardReview = () => {
    Alert.alert('إلغاء المسح', 'سيتم تجاهل الصفحات التي لم تُحفظ بعد.', [
      {text: 'رجوع', style: 'cancel'},
      {text: 'تجاهل', style: 'destructive', onPress: () => {
        setCamPages([]); setReviewAppendId(null); setReviewAfter(null); setScreen('home');
      }},
    ]);
  };
  const confirmReview = async () => {
    if (!camPages.length || camBusy) return;
    const title = reviewTitle.trim() || autoTitle();
    const paths = camPages.map(pg => pg.path);
    const anyFilter = camPages.some(pg => pg.filter && pg.filter !== 'original');
    setCamBusy(true);
    try {
      let savedDoc: Doc;
      if (reviewAppendId) {
        const target = docs.find(d => d.id === reviewAppendId);
        if (!target) throw new Error('المستند الأصلي غير موجود');
        const finalPaths = !anyFilter && (reviewImported ? autoEnhance : autoEnhanceScanned)
          ? await enhanceAll(paths) : paths;
        const stored: string[] = await Native.storePages(target.id, finalPaths);
        const storedOrig: string[] = await Native.storePages(target.id, camPages.map(pg => pg.originalPath || pg.path));
        const newMeta = camPages.map((pg, i) => ({original: storedOrig[i], corners: pg.corners || [], filter: pg.filter || 'original'}));
        savedDoc = {...target, title, pages: [...target.pages, ...stored], pageMeta: [...(target.pageMeta || target.pages.map(() => ({}))), ...newMeta], updatedAt: Date.now()};
        setDocs(prev => prev.map(d => d.id === target.id ? savedDoc : d));
        showToast(`أُضيفت ${stored.length} صفحة إلى «${title}»`);
      } else {
        const finalPaths = !anyFilter && (reviewImported ? autoEnhance : autoEnhanceScanned)
          ? await enhanceAll(paths) : paths;
        const id = `doc_${Date.now()}`;
        const stored: string[] = await Native.storePages(id, finalPaths);
        const storedOrig: string[] = await Native.storePages(id, camPages.map(pg => pg.originalPath || pg.path));
        savedDoc = {
          id, title, folder: reviewFolder === 'الكل' ? 'شخصي' : reviewFolder,
          createdAt: Date.now(), updatedAt: Date.now(), pages: stored, favorite: false,
          pageMeta: camPages.map((pg, i) => ({original: storedOrig[i], corners: pg.corners || [], filter: pg.filter || 'original'})),
        };
        setDocs(prev => [savedDoc, ...prev]);
        showToast(`تم حفظ «${title}» (${stored.length} صفحة)`);
      }
      const after = reviewAfter;
      setCamPages([]); setReviewAppendId(null); setReviewAfter(null);
      autoSyncDoc(savedDoc);
      setCurrentId(savedDoc.id); setPageIdx(0); setScreen('doc');
      if (after === 'pdf') await exportPdf(savedDoc);
      else if (after === 'word') await shareWordDoc(savedDoc);
      else if (after === 'ocr') {
        const text = await getOcrBundle(savedDoc);
        setOcrText(text.trim() ? text : 'لم يُعثر على نص واضح.');
      }
    } catch (e: any) {
      Alert.alert('تعذر الحفظ', String(e?.message || e));
    } finally { setCamBusy(false); setBusy(''); }
  };

  /* ---------- أدوات المستندات (تحويل/تحرير/مرافق) ---------- */
  const openExport = (doc: Doc, format: string, quality?: string) => {
    setExportFormat(format);
    setExportPageSize(defaultPageSize);
    setExportQuality(quality || pdfQuality);
    setExportSearchable(searchablePdf);
    setExportPassword(''); setExportPassword2('');
    setExportDoc(doc);
  };
  const shareWordDoc = async (doc: Doc) => {
    setBusy('جارٍ استخراج النص وإنشاء Word…');
    try {
      const text = await getOcrBundle(doc);
      const file: string = await Native.createTextExport(doc.title, doc.title, text, 'docx', doc.pages, docxImages);
      setBusy('');
      await Native.shareFile(file, 'application/vnd.openxmlformats-officedocument.wordprocessingml.document');
    } catch (e: any) { setBusy(''); Alert.alert('تعذر إنشاء Word', String(e?.message || e)); }
  };
  const qualityNum = (q: string) => q === 'small' ? 62 : q === 'medium' ? 82 : 94;
  const shareLongImage = async (doc: Doc, quality: string) => {
    setBusy('جارٍ دمج الصفحات في صورة طويلة…');
    try {
      const combined: string = doc.pages.length === 1
        ? doc.pages[0] : await Native.combineImages(doc.pages, 'vertical');
      const file: string = await Native.exportImage(combined, 'jpg', qualityNum(quality), doc.title);
      setBusy('');
      await Native.shareFile(file, 'image/jpeg');
    } catch (e: any) { setBusy(''); Alert.alert('تعذر إنشاء الصورة الطويلة', String(e?.message || e)); }
  };
  const shareDocImages = async (doc: Doc, quality: string) => {
    setBusy('جارٍ تجهيز الصور…');
    try {
      const files: string[] = await Native.exportImages(doc.pages, 'jpg', qualityNum(quality), doc.title);
      setBusy('');
      await Native.shareFiles(files, 'image/jpeg');
    } catch (e: any) { setBusy(''); Alert.alert('تعذر تجهيز الصور', String(e?.message || e)); }
  };
  const shareSeparatePdfs = async (doc: Doc, quality: string) => {
    setBusy('جارٍ إنشاء PDF منفصل لكل صفحة…');
    try {
      const files: string[] = [];
      for (let i = 0; i < doc.pages.length; i++) {
        files.push(await makeDocPdf(doc, {
          pages: [doc.pages[i]], pageIdxs: [i],
          name: `${doc.title} - صفحة ${i + 1}`, quality,
        }));
      }
      setBusy('');
      await Native.shareFiles(files, 'application/pdf');
    } catch (e: any) { setBusy(''); Alert.alert('تعذر إنشاء ملفات PDF', String(e?.message || e)); }
  };
  const sharePdfQuality = async (doc: Doc, quality: string) => {
    setBusy(quality === 'small' ? 'جارٍ ضغط PDF…' : 'جارٍ إنشاء PDF قابل للبحث…');
    try {
      const pdf: string = await makeDocPdf(doc, {quality});
      setBusy('');
      await Native.shareFile(pdf, 'application/pdf');
    } catch (e: any) { setBusy(''); Alert.alert('تعذر إنشاء PDF', String(e?.message || e)); }
  };
  const printDoc = async (doc: Doc) => {
    setBusy('جارٍ تجهيز الطباعة…');
    try {
      const pdf: string = await makeDocPdf(doc, {searchable: false});
      setBusy('');
      await Native.printPdf(pdf, `${doc.title}.pdf`);
    } catch (e: any) { setBusy(''); Alert.alert('تعذرت الطباعة', String(e?.message || e)); }
  };
  const ocrWholeDoc = async (doc: Doc) => {
    try {
      const text = await getOcrBundle(doc);
      setOcrText(text.trim() ? text : 'لم يُعثر على نص واضح في المستند.');
    } catch (e: any) { setBusy(''); Alert.alert('تعذر استخراج النص', String(e?.message || e)); }
  };
  const pdfToImages = async () => {
    try {
      const paths: string[] = await Native.pickPdf();
      if (!paths?.length) return;
      setBusy('جارٍ تحويل صفحات PDF إلى صور…');
      const files: string[] = await Native.exportImages(paths, 'jpg', 94, 'PDF-Images');
      setBusy('');
      await Native.shareFiles(files, 'image/jpeg');
    } catch (e: any) { setBusy(''); Alert.alert('تعذر التحويل', String(e?.message || e)); }
  };
  const ocrFromImages = async () => {
    try {
      const paths: string[] = await Native.pickImages();
      if (!paths?.length) return;
      setBusy('جارٍ استخراج النص من الصور…');
      const texts: string[] = await Native.ocrAll(paths, ocrLang);
      setBusy('');
      const joined = texts.map((tx, i) => paths.length > 1 ? `---\n${tx || ''}` : tx || '').join('\n');
      setOcrText(joined.trim() ? joined : 'لم يُعثر على نص واضح في الصور.');
    } catch (e: any) { setBusy(''); Alert.alert('تعذر استخراج النص', String(e?.message || e)); }
  };
  const qrFromImage = async () => {
    try {
      const paths: string[] = await Native.pickImages();
      if (!paths?.length) return;
      const result = await Native.decodeBarcodeImage(paths[0]);
      if (result?.rawValue) setBarcodeResult(result);
      else showToast('مش شايف كود واضح في الصورة دي');
    } catch (e: any) { Alert.alert('تعذر قراءة الكود', String(e?.message || e)); }
  };
  const goEditTool = (doc: Doc, tool: 'signature' | 'watermark' | 'crop' | 'filter') => {
    setCurrentId(doc.id); setPageIdx(0); setScreen('edit');
    if (tool === 'signature') { setDrawTarget('doc'); setStrokes([]); setDrawMode('signature'); }
    if (tool === 'watermark') { setDrawTarget('doc'); setWatermarkText(defaultWatermark); setShowWatermark(true); }
    if (tool === 'crop') setTimeout(() => openCrop(doc.pages[0]), 60);
    if (tool === 'filter') { setEnhancePreviewPath(null); setShowEnhance(true); setShowBefore(false); }
  };
  const runDocTool = (key: string, doc: Doc) => {
    setPickerTool(null);
    switch (key) {
      case 'word': shareWordDoc(doc); break;
      case 'pdf': sharePdfQuality(doc, pdfQuality); break;
      case 'long': shareLongImage(doc, 'high'); break;
      case 'images': shareDocImages(doc, 'high'); break;
      case 'separate': shareSeparatePdfs(doc, pdfQuality); break;
      case 'txt': openExport(doc, 'txt'); break;
      case 'zip': openExport(doc, 'zip'); break;
      case 'compress': sharePdfQuality(doc, 'small'); break;
      case 'print': printDoc(doc); break;
      case 'ocr': ocrWholeDoc(doc); break;
      case 'ocrfix': openOcrFix(doc); break;
      case 'pdfpass': openExport(doc, 'pdf'); break;
      case 'webdav': davUploadDoc(doc); break;
      case 'sign': goEditTool(doc, 'signature'); break;
      case 'watermark': goEditTool(doc, 'watermark'); break;
      case 'crop': goEditTool(doc, 'crop'); break;
      case 'filter': goEditTool(doc, 'filter'); break;
      case 'extract': setExtractDoc(doc); setExtractSel([]); break;
      case 'reorder': setReorderDocId(doc.id); break;
      case 'rename': setRenameDoc(doc); setRenameText(doc.title); break;
      case 'duplicate': duplicateDoc(doc); break;
      case 'smartname': smartRename(doc); break;
      case 'favorite': updateDoc(doc.id, {favorite: !doc.favorite}); showToast(doc.favorite ? 'أُزيل من المفضلة' : 'أُضيف للمفضلة'); break;
      case 'gallery':
        (async () => {
          setBusy('جارٍ الحفظ في المعرض…');
          try {
            for (const pg of doc.pages) await Native.saveToGallery(pg);
            showToast(`حُفظت ${doc.pages.length} صورة في المعرض`);
          } catch (e: any) { Alert.alert('تعذر الحفظ', String(e?.message || e)); }
          finally { setBusy(''); }
        })();
        break;
      default: break;
    }
  };
  const pickDocForTool = (key: string) => {
    if (!docs.length) {
      Alert.alert('لا توجد مستندات بعد', 'امسح أو استورد مستندًا أولًا، وبعدين استخدم الأداة عليه.',
        [{text: 'مسح الآن', onPress: () => openCamera('document')}, {text: 'إلغاء', style: 'cancel'}]);
      return;
    }
    setPickerTool(key);
  };
  const extractToDoc = async () => {
    if (!extractDoc || !extractSel.length) { showToast('اختر صفحة على الأقل'); return; }
    const doc = extractDoc;
    const chosen = [...extractSel].sort((a, b) => a - b).map(i => doc.pages[i]);
    setBusy('جارٍ استخراج الصفحات…');
    try {
      const id = `doc_${Date.now()}`;
      const stored: string[] = await Native.storePages(id, chosen);
      const out: Doc = {...doc, id, title: `${doc.title} - مستخرج`, pages: stored,
        createdAt: Date.now(), updatedAt: Date.now()};
      setDocs(prev => [out, ...prev]);
      setExtractDoc(null);
      setCurrentId(id); setPageIdx(0); setScreen('doc');
      showToast(`استُخرجت ${stored.length} صفحة في مستند جديد`);
    } catch (e: any) { Alert.alert('تعذر الاستخراج', String(e?.message || e)); }
    finally { setBusy(''); }
  };
  const extractToPdf = async () => {
    if (!extractDoc || !extractSel.length) { showToast('اختر صفحة على الأقل'); return; }
    const doc = extractDoc;
    const chosen = [...extractSel].sort((a, b) => a - b).map(i => doc.pages[i]);
    setExtractDoc(null);
    setBusy('جارٍ إنشاء PDF بالصفحات المختارة…');
    try {
      const chosenIdx = [...extractSel].sort((a, b) => a - b);
      const pdf: string = await makeDocPdf(doc, {
        pages: chosen, pageIdxs: chosenIdx, name: `${doc.title} - مستخرج`,
      });
      setBusy('');
      await Native.shareFile(pdf, 'application/pdf');
    } catch (e: any) { setBusy(''); Alert.alert('تعذر إنشاء PDF', String(e?.message || e)); }
  };

  /* ---------- shared bits ---------- */
  const s = styles(t);
  const Chip = ({label, active, onPress}: any) => (
    <Pressable onPress={onPress} style={[s.chip, active && {backgroundColor: t.primary, borderColor: t.primary}]}>
      <Text style={[s.chipText, active && {color: '#fff'}]}>{label}</Text>
    </Pressable>
  );
  const ToolBtn = ({icon, label, onPress, danger}: any) => (
    <Pressable onPress={onPress} style={({pressed}) => [s.toolBtn, pressed && {opacity: 0.65}]}>
      <View style={[s.toolIcon, {backgroundColor: danger ? '#FDECEC' : t.soft}]}>
        <Icon name={icon} size={21} color={danger ? t.danger : t.primaryDark} />
      </View>
      <Text style={[s.toolLabel, danger && {color: t.danger}]}>{label}</Text>
    </Pressable>
  );

  const renderDocItem = (doc: Doc, forceList = false) => (grid && !forceList) ? (
    <Pressable key={doc.id}
      style={({pressed}) => [s.docCard, {flex: 0, width: (W - 40) / 2}, selectedIds.includes(doc.id) && {borderColor: t.primary, borderWidth: 2.5}, pressed && {transform: [{scale: 0.98}]}]}
      onPress={() => { setCurrentId(doc.id); setPageIdx(0); setScreen('doc'); }}
      onLongPress={() => setSelectedIds(prev => prev.includes(doc.id) ? prev.filter(id => id !== doc.id) : [...prev, doc.id])}>
      <Image source={{uri: 'file://' + doc.pages[0]}} style={s.docThumb} resizeMode="cover" />
      <View style={s.pageBadge}><Text style={s.pageBadgeText}>{doc.pages.length} صفحة</Text></View>
      {doc.favorite ? (
        <View style={s.favBadge}><Icon name="star" size={13} color="#FFB020" sw={2.4} /></View>
      ) : null}
      {selectedIds.includes(doc.id) ? (
        <View style={[s.favBadge, {backgroundColor: t.primary}]}><Icon name="check" size={13} color="#fff" sw={3} /></View>
      ) : null}
      <Text style={s.docTitle} numberOfLines={1}>{doc.title}</Text>
      <Text style={s.docMeta} numberOfLines={1}>{fmtDate(doc.updatedAt)} • {doc.folder}</Text>
    </Pressable>
  ) : (
    <Pressable key={doc.id}
      style={({pressed}) => [s.docRow, selectedIds.includes(doc.id) && {borderColor: t.primary, borderWidth: 2.5}, pressed && {opacity: 0.75}]}
      onPress={() => { setCurrentId(doc.id); setPageIdx(0); setScreen('doc'); }}
      onLongPress={() => setSelectedIds(prev => prev.includes(doc.id) ? prev.filter(id => id !== doc.id) : [...prev, doc.id])}>
      <Image source={{uri: 'file://' + doc.pages[0]}} style={s.docRowThumb} resizeMode="cover" />
      <View style={{flex: 1, minWidth: 0}}>
        <Text style={s.docTitle} numberOfLines={1}>{doc.title}</Text>
        <Text style={s.docMeta} numberOfLines={1}>{fmtDate(doc.updatedAt)} • {doc.pages.length} صفحة • {doc.folder}</Text>
      </View>
      {doc.favorite ? <Icon name="star" size={17} color="#FFB020" sw={2.3} /> : null}
      <Pressable style={s.iconBtn} onPress={() => setSheetDoc(doc)}>
        <Icon name="more" size={19} color={t.sub} />
      </Pressable>
    </Pressable>
  );

  const QUICK_TOOLS: {icon: string; label: string; color: string; action: () => void}[] = [
    {icon: 'scan', label: 'مسح ذكي', color: '#0B9B7E', action: () => openCamera('document')},
    {icon: 'file', label: 'PDF', color: '#E5484D', action: () => openCamera('document', undefined, false, {after: 'pdf'})},
    {icon: 'image', label: 'استيراد صور', color: '#2563EB', action: () => doImport()},
    {icon: 'folder', label: 'ملفات', color: '#F59E0B', action: () => doImportPdf()},
    {icon: 'id', label: 'بطاقات', color: '#7C3AED', action: () => openCamera('id')},
    {icon: 'text', label: 'استخراج نص', color: '#DB2777', action: () => openCamera('document', undefined, false, {after: 'ocr'})},
    {icon: 'barcode', label: 'مسح QR', color: '#0891B2', action: () => openCamera('qr')},
    {icon: 'grid', label: 'الكل', color: '#475569', action: () => setScreen('tools')},
  ];

  const renderHome = () => {
    const recent = [...docs].sort((a, b) => b.updatedAt - a.updatedAt)
      .filter(d => query.trim() === '' || d.title.includes(query.trim()))
      .slice(0, query.trim() ? 30 : 6);
    return (
      <ScrollView style={{flex: 1}} contentContainerStyle={{paddingBottom: 176}} showsVerticalScrollIndicator={false}>
        <View style={s.hero}>
          <View style={s.headerRow}>
            <View style={{flex: 1, minWidth: 0}}>
              <Text style={s.heroGreeting}>أهلًا بك 👋</Text>
              <Text style={s.heroTitle} numberOfLines={1}>Advanced Cam Scan</Text>
              <Text style={s.heroSub} numberOfLines={1}>ماسحك الذكي — قص تلقائي وجودة بريميوم</Text>
            </View>
            <View style={s.heroLogo}>
              <Icon name="scan" size={30} color="#fff" sw={2.2} />
            </View>
          </View>
          <View style={s.searchBox}>
            <Icon name="search" size={19} color={t.sub} />
            <TextInput
              value={query} onChangeText={setQuery}
              placeholder="ابحث في مستنداتك…" placeholderTextColor={t.sub}
              style={s.searchInput} returnKeyType="search" />
            {query ? (
              <Pressable onPress={() => setQuery('')} hitSlop={8}><Icon name="x" size={17} color={t.sub} /></Pressable>
            ) : null}
          </View>
          <View style={s.statsRow}>
            <View style={s.stat}><Text style={s.statNum}>{docs.length}</Text><Text style={s.statLbl}>مستند</Text></View>
            <View style={s.statDivider} />
            <View style={s.stat}><Text style={s.statNum}>{totalPages}</Text><Text style={s.statLbl}>صفحة</Text></View>
            <View style={s.statDivider} />
            <View style={s.stat}><Text style={s.statNum}>{docs.filter(d => d.favorite).length}</Text><Text style={s.statLbl}>مفضلة</Text></View>
            <View style={s.statDivider} />
            <View style={s.stat}><Text style={s.statNum}>{folders.length - 1}</Text><Text style={s.statLbl}>مجلد</Text></View>
          </View>
        </View>

        <View style={{paddingHorizontal: 14, marginTop: 14, gap: 10}}>
          <Pressable onPress={simpleScan}
            style={({pressed}) => ({
              flexDirection: 'row', alignItems: 'center', justifyContent: 'center', gap: 10,
              backgroundColor: '#16A34A', borderRadius: 18, paddingVertical: 16,
              opacity: pressed ? 0.85 : 1, elevation: 4,
              shadowColor: '#16A34A', shadowOpacity: 0.35, shadowRadius: 12,
              shadowOffset: {width: 0, height: 5}})}>
            <Icon name="scan" size={24} color="#fff" sw={2.3} />
            <View>
              <Text style={{color: '#fff', fontWeight: '900', fontSize: 16.5, textAlign: 'center'}}>
                مسح بسيط بلمسة واحدة
              </Text>
              <Text style={{color: 'rgba(255,255,255,0.88)', fontWeight: '700', fontSize: 12, textAlign: 'center'}}>
                صوّر واحفظ PDF قابلًا للبحث على طول
              </Text>
            </View>
          </Pressable>
          {inboxPending > 0 ? (
            <Pressable onPress={importFromInbox}
              style={{flexDirection: 'row', alignItems: 'center', gap: 10, backgroundColor: t.card,
                borderRadius: 16, padding: 13, borderWidth: 1.5, borderColor: t.primary}}>
              <Icon name="folder" size={22} color={t.primaryDark} />
              <Text style={{flex: 1, color: t.text, fontWeight: '800', fontSize: 13.5}}>
                في {inboxPending} ملف جديد في مجلد Inbox — اضغط للاستيراد
              </Text>
              <Icon name="download" size={19} color={t.primaryDark} />
            </Pressable>
          ) : null}
        </View>

        <View style={s.sectionHead}>
          <Text style={s.sectionTitle}>أدوات سريعة</Text>
          <Pressable onPress={() => setScreen('tools')} hitSlop={8}>
            <Text style={[s.sectionLink, {color: t.primaryDark}]}>كل الأدوات</Text>
          </Pressable>
        </View>
        <View style={s.quickCard}>
          {QUICK_TOOLS.map(tool => (
            <Pressable key={tool.label} onPress={tool.action}
              style={({pressed}) => [s.quickItem, pressed && {opacity: 0.65}]}>
              <View style={[s.circleIcon, {backgroundColor: tool.color}]}>
                <Icon name={tool.icon} size={24} color="#fff" sw={2} />
              </View>
              <Text style={s.quickLabel} numberOfLines={2}>{tool.label}</Text>
            </Pressable>
          ))}
        </View>

        <View style={s.sectionHead}>
          <Text style={s.sectionTitle}>{query.trim() ? `نتائج البحث (${recent.length})` : 'أحدث المستندات'}</Text>
          <Pressable onPress={() => setScreen('documents')} hitSlop={8}>
            <Text style={[s.sectionLink, {color: t.primaryDark}]}>عرض الكل</Text>
          </Pressable>
        </View>
        <View style={{paddingHorizontal: 14}}>
          {recent.length === 0 ? (
            <View style={s.empty}>
              <Svg width={118} height={118} viewBox="0 0 150 150">
                <Rect x="38" y="22" width="74" height="104" rx="10" fill={t.soft} />
                <Rect x="50" y="42" width="50" height="7" rx="3.5" fill={t.primary} opacity={0.55} />
                <Rect x="50" y="58" width="50" height="7" rx="3.5" fill={t.primary} opacity={0.35} />
                <Rect x="50" y="74" width="34" height="7" rx="3.5" fill={t.primary} opacity={0.35} />
                <Path d="M28 44V34a6 6 0 0 1 6-6h10M106 28h10a6 6 0 0 1 6 6v10M122 104v10a6 6 0 0 1-6 6h-10M44 120H34a6 6 0 0 1-6-6v-10" stroke={t.primary} strokeWidth={5} fill="none" strokeLinecap="round" />
                <Path d="M24 74h102" stroke={t.primary} strokeWidth={3} strokeLinecap="round" opacity={0.7} />
              </Svg>
              <Text style={s.emptyTitle}>{query.trim() ? 'لا نتائج مطابقة' : 'لا توجد مستندات بعد'}</Text>
              <Text style={s.emptySub}>اضغط زر المسح، وسيتعرف التطبيق على حواف المستند ويقصه ويحسّنه تلقائيًا.</Text>
              <Pressable style={s.primaryBtn} onPress={() => openCamera('document')}>
                <Icon name="scan" size={20} color="#fff" />
                <Text style={s.primaryBtnText}>امسح أول مستند</Text>
              </Pressable>
            </View>
          ) : recent.map(doc => renderDocItem(doc, true))}
        </View>
      </ScrollView>
    );
  };

  const renderDocuments = () => (
    <View style={{flex: 1}}>
      <View style={{paddingHorizontal: 16, paddingTop: 18}}>
        <Text style={s.screenTitle}>المستندات</Text>
        <Text style={s.screenSub}>مكتبتك المحلية — {docs.length} مستند • {totalPages} صفحة</Text>
        <View style={[s.searchBox, {marginTop: 4, shadowOpacity: 0.06}]}>
          <Icon name="search" size={19} color={t.sub} />
          <TextInput
            value={query} onChangeText={setQuery}
            placeholder="ابحث بالعنوان…" placeholderTextColor={t.sub}
            style={s.searchInput} returnKeyType="search" />
          {query ? (
            <Pressable onPress={() => setQuery('')} hitSlop={8}><Icon name="x" size={17} color={t.sub} /></Pressable>
          ) : null}
        </View>
      </View>
      <ScrollView horizontal showsHorizontalScrollIndicator={false} style={s.chipsBar} contentContainerStyle={s.chipsContent}>
        {folders.map(f => (
          <Chip key={f} label={f} active={folder === f && !favOnly} onPress={() => { setFolder(f); setFavOnly(false); }} />
        ))}
        <Chip label="★ المفضلة" active={favOnly} onPress={() => setFavOnly(v => !v)} />
        <Chip label="إدارة المجلدات" active={false} onPress={() => setScreen('folders')} />
      </ScrollView>
      <View style={s.toolbar}>
        <Text style={s.toolbarTitle}>{favOnly ? 'المفضلة' : folder === 'الكل' ? 'كل المستندات' : folder} ({visible.length})</Text>
        <View style={{flexDirection: 'row', gap: 8}}>
          {selectedIds.length > 1 ? (
            <Pressable style={[s.iconBtn, {width: 'auto', paddingHorizontal: 12, backgroundColor: t.primary}]} onPress={mergeSelected}>
              <Text style={{color: '#fff', fontWeight: '900', fontSize: 12.5}}>دمج ({selectedIds.length})</Text>
            </Pressable>
          ) : null}
          {selectedIds.length ? (
            <Pressable style={[s.iconBtn, {width: 'auto', paddingHorizontal: 10}]} onPress={() => setSelectedIds([])}>
              <Text style={{color: t.text, fontWeight: '800', fontSize: 12.5}}>إلغاء التحديد</Text>
            </Pressable>
          ) : null}
          <Pressable style={s.iconBtn} onPress={() => { setSortNew(v => !v); showToast(sortNew ? 'الفرز: بالاسم' : 'الفرز: الأحدث'); }}>
            <Icon name="sort" size={19} color={t.text} />
          </Pressable>
          <Pressable style={s.iconBtn} onPress={() => setGrid(v => !v)}>
            <Icon name={grid ? 'list' : 'grid'} size={19} color={t.text} />
          </Pressable>
        </View>
      </View>
      {selectedIds.length ? (
        <Text style={{color: t.sub, fontSize: 12.5, paddingHorizontal: 16, paddingBottom: 6, textAlign: 'right'}}>
          محدد {selectedIds.length} — اضغط مطولًا على مستندات أخرى لإضافتها، ثم «دمج».
        </Text>
      ) : null}
      <FlatList
        style={{flex: 1}}
        key={grid ? 'grid' : 'list'}
        data={visible}
        numColumns={grid ? 2 : 1}
        keyExtractor={d => d.id}
        contentContainerStyle={{padding: 14, paddingBottom: 150, flexGrow: 1}}
        columnWrapperStyle={grid ? {gap: 12} : undefined}
        ListEmptyComponent={(
          <View style={s.empty}>
            <Icon name="folder" size={64} color={t.sub} sw={1.4} />
            <Text style={s.emptyTitle}>لا توجد مستندات هنا</Text>
            <Text style={s.emptySub}>امسح مستندًا جديدًا أو استورد صورًا وستظهر هنا.</Text>
            <Pressable style={s.primaryBtn} onPress={() => openCamera('document')}>
              <Icon name="scan" size={20} color="#fff" />
              <Text style={s.primaryBtnText}>مسح جديد</Text>
            </Pressable>
          </View>
        )}
        renderItem={({item: doc}) => renderDocItem(doc)}
      />
    </View>
  );

  const renderAccount = () => (
    <ScrollView style={{flex: 1}} contentContainerStyle={{padding: 16, paddingBottom: 150}} showsVerticalScrollIndicator={false}>
      <View style={s.screenHero}>
        <View style={{flexDirection: 'row', alignItems: 'center', gap: 14}}>
          <View style={{width: 62, height: 62, borderRadius: 31, backgroundColor: 'rgba(255,255,255,0.18)',
            borderWidth: 1.5, borderColor: 'rgba(255,255,255,0.45)', alignItems: 'center', justifyContent: 'center'}}>
            <Icon name="user" size={32} color="#fff" />
          </View>
          <View style={{flex: 1, minWidth: 0}}>
            <Text style={[s.screenHeroTitle, {fontSize: 21}]} numberOfLines={1}>IBHAMADA</Text>
            <Text style={s.screenHeroSub} numberOfLines={1}>Advanced Cam Scan • الإصدار {APP_VERSION} • محلي بدون حساب</Text>
          </View>
        </View>
        <View style={[s.statsRow, {marginTop: 16}]}>
          <View style={s.stat}><Text style={s.statNum}>{docs.length}</Text><Text style={s.statLbl}>مستند</Text></View>
          <View style={s.statDivider} />
          <View style={s.stat}><Text style={s.statNum}>{totalPages}</Text><Text style={s.statLbl}>صفحة</Text></View>
          <View style={s.statDivider} />
          <View style={s.stat}><Text style={s.statNum}>{folders.length - 1}</Text><Text style={s.statLbl}>مجلد</Text></View>
        </View>
      </View>
      {[
        ['settings', 'الإعدادات', 'الثيمات، OCR، التصدير، قفل التطبيق', () => setScreen('settings')],
        ['folder', 'المجلدات', 'تنظيم المستندات وإنشاء مجلدات', () => setScreen('folders')],
        ['star', 'المفضلة', `${docs.filter(d => d.favorite).length} مستند مفضل`, () => { setFavOnly(true); setScreen('documents'); }],
        ['refresh', 'التحقق من التحديثات', `الإصدار الحالي ${APP_VERSION}`, () => checkForUpdates(true)],
        ['info', 'حول التطبيق', 'Advanced Cam Scan • IBHAMADA', () => setScreen('about')],
        ['shield', 'الخصوصية', 'كل ملفاتك على جهازك فقط', () => setScreen('about')],
      ].map(([icon, title, sub2, action]: any) => (
        <Pressable key={title} style={s.folderRow} onPress={action}>
          <View style={[s.toolIcon, {backgroundColor: t.soft}]}>
            <Icon name={icon} size={22} color={t.primaryDark} />
          </View>
          <View style={{flex: 1, minWidth: 0}}>
            <Text style={s.folderName} numberOfLines={1}>{title}</Text>
            <Text style={s.docMeta} numberOfLines={1}>{sub2}</Text>
          </View>
          <Icon name="forward" size={18} color={t.sub} />
        </Pressable>
      ))}
      <SettingRow icon="moon" title="الوضع الليلي" sub="منفصل عن لون الثيم" value={darkMode} onToggle={toggleDark} />
    </ScrollView>
  );

  const renderFolders = () => (
    <ScrollView style={{flex: 1}} contentContainerStyle={{padding: 16, paddingBottom: 130}}>
      <View style={s.screenHero}>
        <Text style={s.screenHeroTitle}>المجلدات</Text>
        <Text style={s.screenHeroSub}>نظّم مستنداتك حسب النوع</Text>
      </View>
      {folders.map(f => {
        const count = f === 'الكل' ? docs.length : docs.filter(d => d.folder === f).length;
        return (
          <Pressable key={f} style={s.folderRow} onPress={() => { setFolder(f); setScreen('home'); }}>
            <View style={[s.toolIcon, {backgroundColor: t.soft}]}>
              <Icon name="folder" size={22} color={t.primaryDark} />
            </View>
            <View style={{flex: 1}}>
              <Text style={s.folderName}>{f}</Text>
              <Text style={s.docMeta}>{count} مستند</Text>
            </View>
            <Icon name="forward" size={18} color={t.sub} />
          </Pressable>
        );
      })}
      <View style={s.addFolderBox}>
        <TextInput
          value={newFolder} onChangeText={setNewFolder}
          placeholder="اسم مجلد جديد…" placeholderTextColor={t.sub} style={s.addFolderInput} />
        <Pressable
          style={s.primaryBtnSmall}
          onPress={() => {
            const name = newFolder.trim();
            if (!name) return;
            if (folders.includes(name)) { showToast('المجلد موجود بالفعل'); return; }
            setFolders(prev => [...prev, name]); setNewFolder(''); showToast('تم إنشاء المجلد');
          }}>
          <Icon name="plus" size={18} color="#fff" />
          <Text style={s.primaryBtnText}>إضافة</Text>
        </Pressable>
      </View>
    </ScrollView>
  );

  const SettingRow = ({icon, title, sub, value, onToggle}: any) => (
    <Pressable style={s.settingRow} onPress={onToggle}>
      <View style={[s.toolIcon, {backgroundColor: t.soft}]}><Icon name={icon} size={21} color={t.primaryDark} /></View>
      <View style={{flex: 1}}>
        <Text style={s.folderName}>{title}</Text>
        <Text style={s.docMeta}>{sub}</Text>
      </View>
      <View style={[s.switchTrack, value && {backgroundColor: t.primary}]}>
        <View style={[s.switchThumb, value && {transform: [{translateX: 20}]}]} />
      </View>
    </Pressable>
  );

  const SettingsSection = ({icon, title, sub, status}: any) => (
    <View style={{flexDirection: 'row', alignItems: 'center', gap: 11, marginTop: 24, marginBottom: 11, paddingHorizontal: 2}}>
      <View style={{width: 42, height: 42, borderRadius: 14, backgroundColor: t.primary, alignItems: 'center', justifyContent: 'center'}}>
        <Icon name={icon} size={21} color="#fff" />
      </View>
      <View style={{flex: 1}}>
        <Text style={{color: t.text, fontSize: 18, fontWeight: '900', lineHeight: 24, textAlign: 'right'}}>{title}</Text>
        <Text style={{color: t.sub, fontSize: 12.5, lineHeight: 18, textAlign: 'right'}}>{sub}</Text>
      </View>
      {status ? (
        <View style={{backgroundColor: t.soft, borderRadius: 999, paddingHorizontal: 10, paddingVertical: 5, maxWidth: 118}}>
          <Text numberOfLines={1} style={{color: t.primaryDark, fontSize: 11.5, fontWeight: '900'}}>{status}</Text>
        </View>
      ) : null}
    </View>
  );

  const renderSettings = () => {
    const sq = settingsQuery.trim().toLowerCase();
    const match = (keywords: string) => !sq || keywords.toLowerCase().includes(sq);
    const anyMatch = [
      'المظهر الثيم ليلي فاتح لون theme dark light appearance',
      'المسح القص ذكاء اصطناعي نماذج docaligner ai crop scan تحسين',
      'فهم بصري ذكي نموذج حزمة تنزيل vision lfm تلخيص ترجمة',
      'ocr لغة استخراج نص عربي إنجليزي',
      'تصدير pdf جودة مقاس علامة مائية بحث بسيط export',
      'تخزين مزامنة webdav inbox مجلد شبكة سكانر escl airscan حفظ',
      'أمان خصوصية قفل رقم سري pin privacy security',
      'تحديثات حول التطبيق إصدار update about version',
    ].some(match);
    return (
    <ScrollView style={{flex: 1}} contentContainerStyle={{padding: 16, paddingBottom: 140}} keyboardShouldPersistTaps="handled">
      <View style={s.screenHero}>
        <Text style={s.screenHeroTitle}>الإعدادات</Text>
        <Text style={s.screenHeroSub}>كل خيارات Advanced Cam Scan منظمة في أقسام واضحة — محلي بدون حساب</Text>
      </View>
      <View style={{flexDirection: 'row', alignItems: 'center', gap: 10, backgroundColor: t.card,
        borderWidth: 1, borderColor: t.line, borderRadius: 18, paddingHorizontal: 14, minHeight: 54}}>
        <Icon name="search" size={20} color={t.sub} />
        <TextInput value={settingsQuery} onChangeText={setSettingsQuery}
          placeholder="ابحث في الإعدادات… مثال: ثيم، OCR، WebDAV"
          placeholderTextColor={t.sub}
          style={{flex: 1, color: t.text, fontSize: 15, fontWeight: '700', paddingVertical: 12, textAlign: 'right'}} />
        {settingsQuery ? (
          <Pressable onPress={() => setSettingsQuery('')} hitSlop={10}
            style={{width: 32, height: 32, borderRadius: 16, backgroundColor: t.soft, alignItems: 'center', justifyContent: 'center'}}>
            <Icon name="x" size={16} color={t.text} />
          </Pressable>
        ) : null}
      </View>
      {!sq ? (
        <View style={[s.infoCard, {marginTop: 14}]}>
          <Text style={s.infoTitle}>ملخص سريع</Text>
          <View style={{flexDirection: 'row', flexWrap: 'wrap', gap: 8, marginTop: 11}}>
            <Chip label={`المظهر: ${appearance === 'dark' ? 'ليلي' : appearance === 'light' ? 'فاتح' : 'حسب الجهاز'}`} active onPress={() => setSettingsQuery('المظهر')} />
            <Chip label={`القص: ${aiMode === 'auto' ? 'تلقائي ذكي' : aiMode === 'fast' ? 'سريع' : aiMode === 'balanced' ? 'متوازن' : 'أقصى دقة'}`} active onPress={() => setSettingsQuery('القص')} />
            <Chip label={`OCR: ${OCR_LANGS.find(l => l.key === ocrLang)?.label || ocrLang}`} active onPress={() => setSettingsQuery('OCR')} />
            <Chip label={vision?.installed ? (vision.enabled ? 'الفهم البصري: مفعّل' : 'الفهم البصري: منزّل') : 'الفهم البصري: غير منزّل'} active={!!vision?.enabled} onPress={() => setSettingsQuery('بصري')} />
            <Chip label={searchablePdf ? 'PDF قابل للبحث: مفعّل' : 'PDF قابل للبحث: متوقف'} active={searchablePdf} onPress={() => setSettingsQuery('PDF')} />
            <Chip label={pinHash ? 'القفل: مفعّل' : 'القفل: متوقف'} active={!!pinHash} onPress={() => setSettingsQuery('قفل')} />
          </View>
          <Text style={[s.infoText, {marginTop: 10}]}>اضغط أي حالة للانتقال لقسمها، أو ابحث بالاسم.</Text>
        </View>
      ) : null}
      {!anyMatch ? (
        <View style={[s.infoCard, {marginTop: 18, alignItems: 'center', paddingVertical: 28}]}>
          <Icon name="search" size={34} color={t.sub} />
          <Text style={[s.infoTitle, {marginTop: 12, textAlign: 'center'}]}>لا توجد إعدادات مطابقة</Text>
          <Text style={[s.infoText, {textAlign: 'center'}]}>جرّب كلمة أخرى مثل: ثيم، قص، OCR، PDF، WebDAV، قفل.</Text>
          <Pressable style={[s.ghostBtn, {marginTop: 14, paddingHorizontal: 22}]} onPress={() => setSettingsQuery('')}>
            <Text style={{color: t.text, fontWeight: '900'}}>عرض كل الإعدادات</Text>
          </Pressable>
        </View>
      ) : null}
      <View style={{display: match('المظهر الثيم ليلي فاتح لون theme dark light appearance') ? 'flex' : 'none'}}>
        <SettingsSection icon="sun" title="المظهر والثيم" sub="الوضع الفاتح والليلي ولون التطبيق" status={appearance === 'dark' ? 'ليلي' : appearance === 'light' ? 'فاتح' : 'حسب الجهاز'} />
      <View style={s.infoCard}>
        <Text style={s.infoTitle}>المظهر</Text>
        <Text style={s.infoText}>الوضع منفصل عن لون الثيم: تغيير اللون لا يفعّل الليلي أبدًا.</Text>
        <View style={{flexDirection: 'row', gap: 8, marginTop: 12}}>
          {([['light', 'فاتح'], ['dark', 'ليلي'], ['system', 'حسب الجهاز']] as const).map(([key, label]) => (
            <Chip key={key} label={label} active={appearance === key} onPress={() => setAppearance(key)} />
          ))}
        </View>
        <Text style={[s.infoTitle, {marginTop: 18}]}>لون الثيم</Text>
        <View style={{flexDirection: 'row', flexWrap: 'wrap', marginTop: 12, marginHorizontal: -4}}>
          {THEMES.map(th => {
            const selected = colorTheme === th.key;
            return (
              <Pressable key={th.key} onPress={() => setColorTheme(th.key)}
                style={{width: '20%', paddingHorizontal: 4, marginBottom: 8}}>
                <View style={{alignItems: 'center', paddingVertical: 9, paddingHorizontal: 2, borderRadius: 14,
                  backgroundColor: selected ? t.soft : 'transparent',
                  borderWidth: selected ? 2 : 1, borderColor: selected ? t.primary : t.line}}>
                  <View>
                    <View style={{width: 30, height: 30, borderRadius: 15, backgroundColor: th.swatch,
                      borderWidth: 1, borderColor: t.line}} />
                    {selected ? (
                      <View style={{position: 'absolute', bottom: -4, end: -4, width: 17, height: 17,
                        borderRadius: 9, backgroundColor: t.primary, borderWidth: 2, borderColor: t.card,
                        alignItems: 'center', justifyContent: 'center'}}>
                        <Icon name="check" size={10} color="#fff" sw={3.2} />
                      </View>
                    ) : null}
                  </View>
                  <Text numberOfLines={1} style={{color: selected ? t.primaryDark : t.text, fontSize: 11,
                    fontWeight: '700', marginTop: 6, textAlign: 'center'}}>{th.label}</Text>
                </View>
              </Pressable>
            );
          })}
        </View>
      </View>
      <SettingRow icon="moon" title="الوضع الليلي" sub="مفتاح سريع — لا يتأثر بتغيير لون الثيم" value={darkMode} onToggle={toggleDark} />
      </View>
      <View style={{display: match('المسح القص ذكاء اصطناعي نماذج docaligner ai crop scan تحسين') ? 'flex' : 'none'}}>
        <SettingsSection icon="scan" title="المسح والقص والذكاء الاصطناعي" sub="نماذج تحديد الزوايا والقص الأوتوماتيك وفك الانحناء" status={aiMode === 'auto' ? 'تلقائي ذكي' : aiMode} />
      <View style={s.infoCard}>
        <Text style={s.infoTitle}>نماذج الذكاء الاصطناعي</Text>
        <Text style={s.infoText}>ثلاثة نماذج DocAligner تعمل أوفلاين بالكامل داخل التطبيق، كل نموذج لمهمته: LCNet100 السريع (2.4MB) للتحديد الحي، FastViT-T8 المتوازن (3.6MB)، وFastViT-SA24 الأقوى (25MB) للقص النهائي بعد الالتقاط والاستيراد، مع محرك كلاسيكي احتياطي عند ضعف الثقة. وفك انحناء صفحات الكتاب والمستندات بنموذج AADD أوفلاين (حوالي 7.6MB، مع UVDoc احتياطي) من مود الكتاب أو زر «فك انحناء» في المراجعة والتحرير.</Text>
        <View style={{flexDirection: 'row', flexWrap: 'wrap', gap: 8, marginTop: 12}}>
          {([['auto', 'تلقائي ذكي'], ['fast', 'سريع'], ['balanced', 'متوازن'], ['max', 'أقصى دقة']] as const).map(([key, label]) => (
            <Chip key={key} label={label} active={aiMode === key} onPress={() => {
              setAiMode(key);
              Native.setAiMode?.(key).catch(() => {});
            }} />
          ))}
        </View>
        <Text style={[s.infoText, {marginTop: 10}]}>
          {aiMode === 'auto' ? 'تلقائي ذكي: تحديد حي سريع بـ LCNet100 وقص نهائي بأقوى نموذج SA24 مع تسلسل احتياطي.'
            : aiMode === 'fast' ? 'سريع: LCNet100 للتحديد والقص — أخف على البطارية والأجهزة الضعيفة.'
            : aiMode === 'balanced' ? 'متوازن: تحديد حي بـ FastViT-T8 وقص نهائي بـ SA24.'
            : 'أقصى دقة: SA24 الأقوى للتحديد الحي والقص معًا — أثقل على البطارية.'}
        </Text>
      </View>
      </View>
      <View style={{display: match('فهم بصري ذكي نموذج حزمة تنزيل vision lfm تلخيص ترجمة') ? 'flex' : 'none'}}>
        <SettingsSection icon="eye" title="الفهم البصري الذكي" sub="حزمة اختيارية لفهم الصفحة والتلخيص والترجمة" status={vision?.installed ? (vision.enabled ? 'مفعّل' : 'منزّل') : 'غير منزّل'} />
      <View style={s.infoCard}>
        <Text style={s.infoTitle}>فهم بصري ذكي (اختياري)</Text>
        <Text style={s.infoText}>
          نموذج LFM2.5-VL-450M من Liquid AI لفهم الصفحة والتلخيص والترجمة واستخراج البيانات
          والإجابة عن أسئلة عنها — زيادة على النماذج الموجودة، مش بديل عنها. الحزمة حوالي 317MB
          بتتنزّل مرة واحدة باختيارك (مش داخل التطبيق) وبعدها بتشتغل أوفلاين بالكامل على
          معالجات arm64، مع التحقق من بصمة SHA256 الرسمية قبل التثبيت.
        </Text>
        <Text style={[s.infoText, {marginTop: 8}]}>
          {!vision ? 'جارٍ قراءة حالة الحزمة…'
            : !vision.arm64 ? 'جهازك الحالي مش arm64 — الحزمة غير مدعومة عليه.'
            : vision.installed
              ? `الحزمة منزّلة على الجهاز (${fmtMB(vision.installedBytes)})${vision.verified ? ' وبصمتها متحققة ✓' : ''} — ${vision.enabled ? 'مفعّلة' : 'غير مفعّلة'}.`
              : vision.downloadedBytes > 0
                ? `اتنزّل ${fmtMB(vision.downloadedBytes)} من حوالي ${fmtMB(vision.totalApproxBytes)} — تقدر تستأنف من نفس المكان.`
                : `لسه ما اتنزلتش — الحجم حوالي ${fmtMB(vision.totalApproxBytes)}.`}
        </Text>
        {visionProgress ? (
          <View style={{marginTop: 12}}>
            <View style={{height: 10, borderRadius: 5, backgroundColor: t.soft, overflow: 'hidden'}}>
              <View style={{height: 10, borderRadius: 5, backgroundColor: t.primary,
                width: `${Math.max(2, Math.min(100, visionProgress.percent))}%`}} />
            </View>
            <Text style={[s.infoText, {marginTop: 7}]}>
              جارٍ التنزيل… {fmtMB(visionProgress.downloaded)} من حوالي {fmtMB(visionProgress.total)} ({Math.floor(visionProgress.percent)}٪)
            </Text>
            <Pressable style={[s.ghostBtn, {marginTop: 10}]}
              onPress={() => Native.visionCancelDownload().catch(() => {})}>
              <Text style={{color: t.text, fontWeight: '800'}}>إلغاء التنزيل (الاستئناف محفوظ)</Text>
            </Pressable>
          </View>
        ) : (
          <View style={{gap: 9, marginTop: 12}}>
            {!vision?.installed ? (
              <Pressable style={[s.primaryBtn, {justifyContent: 'center', marginTop: 0}]}
                onPress={downloadVisionPack}>
                <Icon name="download" size={18} color="#fff" />
                <Text style={s.primaryBtnText}>
                  {vision && vision.downloadedBytes > 0 ? 'استئناف تنزيل الحزمة' : 'تنزيل الحزمة (حوالي 317MB)'}
                </Text>
              </Pressable>
            ) : (
              <Pressable style={[s.primaryBtn, {justifyContent: 'center', marginTop: 0}]}
                onPress={toggleVision}>
                <Icon name="eye" size={18} color="#fff" />
                <Text style={s.primaryBtnText}>{vision.enabled ? 'إيقاف الفهم البصري' : 'تفعيل الفهم البصري'}</Text>
              </Pressable>
            )}
            {vision?.installed || (vision && vision.downloadedBytes > 0) ? (
              <Pressable style={[s.ghostBtn, {}]} onPress={deleteVisionPack}>
                <Text style={{color: t.danger, fontWeight: '800'}}>حذف الحزمة من الجهاز</Text>
              </Pressable>
            ) : null}
          </View>
        )}
        <Text style={[s.infoText, {marginTop: 10}]}>
          تنبيه: النموذج صغير وسريع لكنه ممكن يغلط في الأرقام والأسماء — راجع أي رقم مهم
          ضد استخراج النص OCR أو الصورة الأصلية قبل الاعتماد عليه. ترخيص النموذج:
          LFM Open License v1.0 من Liquid AI، والمحرك llama.rn بترخيص MIT.
        </Text>
      </View>
      </View>
      <View style={{display: match('ocr لغة استخراج نص عربي إنجليزي') ? 'flex' : 'none'}}>
        <SettingsSection icon="text" title="OCR واللغة" sub="لغة استخراج النص من الصفحات أوفلاين" status={OCR_LANGS.find(l => l.key === ocrLang)?.label} />
      <View style={s.infoCard}>
        <Text style={s.infoTitle}>لغة استخراج النص OCR</Text>
        <Text style={s.infoText}>عربي وإنجليزي بنموذج PP-OCRv5 الذكي أوفلاين على الجهاز بدون إنترنت.</Text>
        <View style={{flexDirection: 'row', flexWrap: 'wrap', gap: 8, marginTop: 12}}>
          {OCR_LANGS.map(l => (
            <Chip key={l.key} label={l.label} active={ocrLang === l.key} onPress={() => setOcrLang(l.key)} />
          ))}
        </View>
      </View>
      </View>
      <View style={{display: match('المسح القص ذكاء اصطناعي نماذج docaligner ai crop scan تحسين') ? 'flex' : 'none'}}>
        <SettingsSection icon="wand" title="تحسين الصور" sub="تحسين خفيف اختياري — الأصل محفوظ افتراضيًا" status={autoEnhance || autoEnhanceScanned ? 'مفعّل' : 'الأصل'} />
      <SettingRow icon="wand" title="تحسين خفيف للصور المستوردة" sub="اختياري — الافتراضي حفظ الأصل كما هو بدون تعديل" value={autoEnhance} onToggle={() => setAutoEnhance(v => !v)} />
      <SettingRow icon="scan" title="تحسين خفيف بعد المسح" sub="اختياري — الافتراضي حفظ المسح الأصلي بجودته الكاملة" value={autoEnhanceScanned} onToggle={() => setAutoEnhanceScanned(v => !v)} />
      </View>
      <View style={{display: match('تصدير pdf جودة مقاس علامة مائية بحث بسيط export') ? 'flex' : 'none'}}>
        <SettingsSection icon="file" title="التصدير وPDF" sub="المقاس والجودة والعلامة المائية وPDF القابل للبحث" status={defaultPageSize} />
      <View style={s.infoCard}>
        <Text style={s.infoTitle}>إعدادات التصدير الافتراضية</Text>
        <Text style={s.infoText}>مقاس الصفحة</Text>
        <View style={{flexDirection: 'row', flexWrap: 'wrap', gap: 8, marginTop: 9}}>
          {['A4', 'A5', 'A3', 'LETTER', 'LEGAL'].map(size => (
            <Chip key={size} label={size} active={defaultPageSize === size} onPress={() => setDefaultPageSize(size)} />
          ))}
        </View>
        <Text style={[s.infoText, {marginTop: 14}]}>جودة PDF والصور</Text>
        <View style={{flexDirection: 'row', flexWrap: 'wrap', gap: 8, marginTop: 9}}>
          {[['high', 'عالية'], ['medium', 'متوسطة'], ['small', 'مضغوطة']].map(([key, label]) => (
            <Chip key={key} label={label} active={pdfQuality === key} onPress={() => setPdfQuality(key)} />
          ))}
        </View>
        <Text style={[s.infoText, {marginTop: 14}]}>علامة مائية افتراضية في PDF</Text>
        <TextInput value={defaultWatermark} onChangeText={setDefaultWatermark}
          placeholder="مثال: نسخة IBHAMADA" placeholderTextColor={t.sub} style={s.modalInput} />
      </View>
      <View style={s.infoCard}>
        <Text style={s.infoTitle}>PDF قابل للبحث والمسح البسيط</Text>
        <Text style={s.infoText}>
          PDF القابل للبحث بيحط طبقة نص عربية وإنجليزية غير مرئية فوق صورة الصفحة،
          فتقدر تبحث وتنسخ النص من أي قارئ PDF. النص المصحح من شاشة «تصحيح OCR»
          هو اللي بيظهر في الطبقة دي وفي TXT وWord.
        </Text>
      </View>
      <SettingRow icon="text" title="PDF قابل للبحث افتراضيًا" sub="طبقة نص OCR فوق الصورة عند التصدير والمشاركة" value={searchablePdf} onToggle={() => setSearchablePdf(v => !v)} />
      <SettingRow icon="scan" title="وضع المسح البسيط" sub="زر لمسة واحدة في الرئيسية: صوّر واحفظ PDF قابلًا للبحث" value={simpleMode} onToggle={() => setSimpleMode(v => !v)} />
      </View>
      <View style={{display: match('تخزين مزامنة webdav inbox مجلد شبكة سكانر escl airscan حفظ') ? 'flex' : 'none'}}>
        <SettingsSection icon="folder" title="التخزين والمزامنة والشبكة" sub="WebDAV ومجلد الحفظ/Inbox والسكانر الشبكي" status={davUrl || folderName ? 'مهيأ' : 'غير مهيأ'} />
      <View style={s.infoCard}>
        <Text style={s.infoTitle}>المزامنة والحفظ التلقائي</Text>
        <Text style={s.infoText}>
          WebDAV لخادمك انت (Nextcloud أو NAS مثلًا) — كلمة المرور بتتخزن مشفرة
          بمفتاح Android Keystore على الجهاز بس. ومجلد الحفظ/Inbox بتختاره بنفسك
          من منتقي مجلدات النظام، من غير أي إذن تخزين.
        </Text>
        <View style={{gap: 9, marginTop: 12}}>
          <Pressable style={[s.primaryBtn, {justifyContent: 'center', marginTop: 0}]}
            onPress={() => { setSyncSheet('webdav'); refreshSyncInfo(); }}>
            <Icon name="share" size={18} color="#fff" />
            <Text style={s.primaryBtnText}>إعدادات WebDAV{davUrl ? ' — مهيأ' : ''}</Text>
          </Pressable>
          <Pressable style={[s.ghostBtn, {}]}
            onPress={() => { setSyncSheet('folder'); refreshSyncInfo(); }}>
            <Text style={{color: t.text, fontWeight: '900'}}>
              مجلد الحفظ التلقائي / Inbox{folderName ? ` — ${folderName}` : ''}
            </Text>
          </Pressable>
          <Pressable style={[s.ghostBtn, {}]}
            onPress={() => { setSyncSheet('escl'); refreshSyncInfo(); }}>
            <Text style={{color: t.text, fontWeight: '900'}}>سكانر شبكي eSCL / AirScan</Text>
          </Pressable>
        </View>
      </View>
      <SettingRow icon="share" title="رفع تلقائي إلى WebDAV عند الحفظ" sub="يرفع PDF القابل للبحث بعد حفظ أي مستند جديد" value={webDavAuto} onToggle={() => setWebDavAuto(v => !v)} />
      <SettingRow icon="folder" title="حفظ تلقائي في المجلد عند الحفظ" sub="يحفظ نسخة PDF في مجلد الحفظ/Inbox المختار" value={autoSaveFolder} onToggle={() => setAutoSaveFolder(v => !v)} />
      </View>
      <View style={{display: match('أمان خصوصية قفل رقم سري pin privacy security') ? 'flex' : 'none'}}>
        <SettingsSection icon="shield" title="الأمان والخصوصية" sub="قفل التطبيق وحماية مستنداتك على الجهاز" status={pinHash ? 'القفل مفعّل' : 'بدون قفل'} />
      <View style={s.infoCard}>
        <Text style={s.infoTitle}>قفل التطبيق برقم سري</Text>
        <Text style={s.infoText}>قفل بسيط داخل التطبيق. اكتب 4 أرقام أو أكثر ثم فعّل، أو اتركه فارغًا واضغط إلغاء القفل.</Text>
        <TextInput value={pinInput} onChangeText={setPinInput} keyboardType="number-pad"
          secureTextEntry placeholder="الرقم السري" placeholderTextColor={t.sub} style={s.modalInput} />
        <View style={{flexDirection: 'row', gap: 10, marginTop: 12}}>
          <Pressable style={[s.primaryBtn, {flex: 1, justifyContent: 'center', marginTop: 0}]} onPress={async () => {
            if (pinInput.length < 4) { showToast('اكتب 4 أرقام على الأقل'); return; }
            setPinHash(await Native.hashText(pinInput)); setPinInput(''); showToast('تم تفعيل قفل التطبيق');
          }}>
            <Icon name="lock" size={18} color="#fff" /><Text style={s.primaryBtnText}>تفعيل القفل</Text>
          </Pressable>
          <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => { setPinHash(''); setPinInput(''); showToast('تم إلغاء القفل'); }}>
            <Text style={{color: t.text, fontWeight: '800'}}>إلغاء القفل</Text>
          </Pressable>
        </View>
      </View>
      </View>
      <View style={{display: match('تحديثات حول التطبيق إصدار update about version') ? 'flex' : 'none'}}>
        <SettingsSection icon="info" title="التحديثات وحول التطبيق" sub="الإصدار الحالي والتحقق من التحديثات ومعلومات المطور" status={APP_VERSION} />
        <Pressable style={s.settingRow} onPress={() => checkForUpdates(true)}>
          <View style={[s.toolIcon, {backgroundColor: t.soft}]}><Icon name="download" size={21} color={t.primaryDark} /></View>
          <View style={{flex: 1}}>
            <Text style={s.folderName}>التحقق من التحديثات</Text>
            <Text style={s.docMeta}>الإصدار الحالي {APP_VERSION} — يتحقق من GitHub الرسمي</Text>
          </View>
          <Icon name="refresh" size={18} color={t.sub} />
        </Pressable>
      <Pressable style={s.settingRow} onPress={() => setScreen('about')}>
        <View style={[s.toolIcon, {backgroundColor: t.soft}]}><Icon name="info" size={21} color={t.primaryDark} /></View>
        <View style={{flex: 1}}>
          <Text style={s.folderName}>حول التطبيق</Text>
          <Text style={s.docMeta}>Advanced Cam Scan • IBHAMADA</Text>
        </View>
        <Icon name="forward" size={18} color={t.sub} />
      </Pressable>
      <View style={s.infoCard}>
        <Text style={s.infoTitle}>عن المسح الذكي</Text>
        <Text style={s.infoText}>
          زر المسح يستخدم ML Kit من Google: كشف تلقائي لحواف المستند، قص وتصحيح منظور،
          تحسين إضاءة، ومسح متتابع لصفحات متعددة. استخراج النص OCR يدعم العربية بمحرك
          PP-OCRv5 من PaddlePaddle (Apache-2.0) للعربية والإنجليزية أوفلاين بالكامل،
          مع Tesseract وML Kit احتياطيًا عند الحاجة.
        </Text>
      </View>
      <View style={s.infoCard}>
        <Text style={s.infoTitle}>الخصوصية</Text>
        <Text style={s.infoText}>كل مستنداتك محفوظة على جهازك فقط. لا حساب ولا رفع سحابي، ولا صور تُرفع لأي خادم إلا بمزامنة تفعّلها بنفسك.</Text>
      </View>
      </View>
    </ScrollView>
    );
  };

  const renderAbout = () => (
    <ScrollView style={{flex: 1}} contentContainerStyle={{padding: 18, paddingBottom: 130}}>
      <View style={{alignItems: 'center', paddingVertical: 24}}>
        <View style={{
          width: 110, height: 110, borderRadius: 34, overflow: 'hidden',
          alignItems: 'center', justifyContent: 'center', elevation: 8,
          shadowColor: t.primaryDark, shadowOpacity: 0.4, shadowRadius: 16, shadowOffset: {width: 0, height: 8},
        }}>
          <GradientBg from={t.primary} to={t.header} />
          <Icon name="scan" size={54} color="#fff" sw={2.2} />
          <Text style={{color: '#fff', fontSize: 19, fontWeight: '900', marginTop: 2}}>ACS</Text>
        </View>
        <Text style={[s.screenTitle, {textAlign: 'center', marginTop: 18}]}>Advanced Cam Scan</Text>
        <Text style={[s.screenSub, {textAlign: 'center'}]}>ماسح مستندات ذكي واحترافي</Text>
        <Text style={{color: t.primaryDark, fontWeight: '900', fontSize: 15}}>الإصدار {APP_VERSION}</Text>
      </View>
      <View style={s.infoCard}>
        <Text style={s.infoTitle}>المطور</Text>
        <Text style={[s.infoText, {fontSize: 18, color: t.text, fontWeight: '900'}]}>IBHAMADA</Text>
        <Pressable onPress={() => Linking.openURL('https://github.com/Ibhamada0/advanced-cam-scan')}>
          <Text style={[s.infoText, {color: t.primaryDark, fontWeight: '800', textDecorationLine: 'underline'}]}>
            github.com/Ibhamada0/advanced-cam-scan
          </Text>
        </Pressable>
      </View>
      <View style={s.infoCard}>
        <Text style={s.infoTitle}>تحديثات التطبيق</Text>
        <Text style={s.infoText}>يتحقق التطبيق تلقائيًا من أحدث إصدار على GitHub عند الفتح، ويفتح رابط التنزيل الرسمي في المتصفح للتثبيت — بدون إذن تثبيت حزم، توافقًا مع Play Protect.</Text>
        <Pressable style={[s.primaryBtn, {justifyContent: 'center'}]} onPress={() => checkForUpdates(true)}>
          <Icon name="download" size={18} color="#fff" />
          <Text style={s.primaryBtnText}>التحقق من التحديثات</Text>
        </Pressable>
      </View>
      <View style={s.infoCard}>
        <Text style={s.infoTitle}>Play Protect</Text>
        <Text style={s.infoText}>لأن التطبيق يُثبّت من خارج Google Play وغير مسجّل بعد لدى Google، قد يظهر تحذير Play Protect عند التثبيت. التطبيق لا يطلب إذن تثبيت الحزم ولا التخزين، وملفاتك محلية. ثبّت فقط من صفحة الإصدارات الرسمية على GitHub وتحقق من بصمة MD5 المنشورة مع كل إصدار.</Text>
      </View>
      <View style={s.infoCard}>
        <Text style={s.infoTitle}>عن التطبيق</Text>
        <Text style={s.infoText}>
          Advanced Cam Scan يمسح المستندات وبطاقات الهوية والكتب، ويكتشف الحواف ويقص ويصحح
          المنظور تلقائيًا، مع تحسين صور احترافي وتصدير PDF وWord وTXT وJPG وPNG وWEBP وZIP.
          كل الملفات محفوظة محليًا على جهازك دون حساب أو رفع سحابي.
        </Text>
      </View>
      <View style={s.infoCard}>
        <Text style={s.infoTitle}>ملاحظات تقنية</Text>
        <Text style={s.infoText}>
          كاميرا المسح داخل التطبيق بـ CameraX مع قص تلقائي، ومسح QR بـ ML Kit وZXing (Apache-2.0)، واستخراج النص
          بنماذج PP-OCRv5 من PaddlePaddle (Apache-2.0) أوفلاين: كشف سطور (حوالي 1.4MB) وتعرف عربي
          (حوالي 2.2MB) وإنجليزي (حوالي 2.2MB) مع ترتيب قراءة هندسي، وTesseract وML Kit احتياطيًا.
          تحديد زوايا المستند بثلاثة نماذج ذكاء اصطناعي DocAligner من DocsaidLab (Apache-2.0)
          تعمل أوفلاين بالكامل بمحرك TensorFlow Lite: LCNet100 (حوالي 2.4MB) للتحديد الحي السريع،
          FastViT-T8 (حوالي 3.6MB) للتوازن، وFastViT-SA24 الأقوى (حوالي 25MB) للقص النهائي،
          مع اختيار الوضع من الإعدادات ومحرك كشف كلاسيكي احتياطي عند ضعف الثقة. فك انحناء الصفحات المنحنية بنموذج AADD (AAAI 2026، MIT، حوالي 7.6MB TFLite) مع UVDoc من PaddlePaddle (Apache-2.0) احتياطيًا، أوفلاين بالكامل. لا صور تُرفع لأي خادم.
        </Text>
      </View>
      <View style={s.infoCard}>
        <Text style={s.infoTitle}>الفهم البصري الذكي والتراخيص</Text>
        <Text style={s.infoText}>
          اختياري من الإعدادات: نموذج LFM2.5-VL-450M من Liquid AI (حوالي 317MB، يتنزّل مرة
          واحدة ببصمة SHA256 رسمية ومش داخل التطبيق) لفهم الصفحة والتلخيص والترجمة واستخراج
          البيانات والأسئلة، أوفلاين بالكامل على arm64 بمحرك llama.rn (MIT) المبني على
          llama.cpp (MIT). ترخيص النموذج: LFM Open License v1.0 من Liquid AI. النموذج صغير
          وممكن يغلط في الأرقام — راجعها ضد OCR أو الأصل.
        </Text>
      </View>
      <View style={s.infoCard}>
        <Text style={s.infoTitle}>جديد في 4.10.3</Text>
        <Text style={s.infoText}>
          اتجاه RTL بقى مفروضًا على التطبيق كله بغض النظر عن لغة الجهاز: القوائم
          والرئيسية والإعدادات والقوائم المنبثقة تبدأ من اليمين، وأسهم صفوف القوائم
          تشير لاتجاه التقدم الصحيح، والقوائم الأفقية تبدأ من اليمين. تنظيم الإعدادات
          الاحترافي وإصلاحات قص الشاشة الرئيسية زي ما هي.
        </Text>
      </View>
      <View style={s.infoCard}>
        <Text style={s.infoTitle}>جديد في 4.10</Text>
        <Text style={s.infoText}>
          فهم بصري ذكي اختياري (LFM2.5-VL-450M) من الإعدادات، وإصلاح شامل لفك الانحناء:
          سقف أبعاد دقيق، استدلال CPU أولًا مع إعادة محاولة عند الشبكة غير السليمة،
          تدوير الصفحات الأفقية تلقائيًا، ورسالة سبب واضحة عند أي فشل.
        </Text>
      </View>
      <View style={s.infoCard}>
        <Text style={s.infoTitle}>جديد في 4.8</Text>
        <Text style={s.infoText}>
          PDF قابل للبحث بطبقة نص عربية وإنجليزية، مراجعة وتصحيح OCR كلمة كلمة
          بثقة ملونة، قفل PDF بكلمة مرور بتشفير AES-128 حقيقي، وضع مسح بسيط
          بلمسة واحدة، مزامنة WebDAV لخادمك، مجلد حفظ تلقائي/Inbox، ومسح من
          سكانر شبكي eSCL/AirScan. كل ده بتنفيذ أصلي داخل التطبيق من غير مكتبات
          PDF أو مزامنة خارجية؛ خط Tajawal المدمج في طبقة النص بترخيص OFL.
          WebDAV والسكانر الشبكي بيشتغلوا على شبكتك وخادمك انت بس.
        </Text>
      </View>
    </ScrollView>
  );

  const TOOL_TABS: {key: string; label: string}[] = [
    {key: 'scan', label: 'مسح'},
    {key: 'import', label: 'استيراد'},
    {key: 'convert', label: 'تحويل'},
    {key: 'edit', label: 'تحرير'},
    {key: 'util', label: 'مرافق'},
  ];
  type ToolDef = {icon: string; label: string; color: string; action: () => void};
  const TOOLS_BY_TAB: Record<string, ToolDef[]> = {
    scan: [
      {icon: 'scan', label: 'مسح ذكي', color: '#0B9B7E', action: () => openCamera('document')},
      {icon: 'layers', label: 'مسح متتابع', color: '#2563EB', action: () => openCamera('document', undefined, true)},
      {icon: 'id', label: 'بطاقات هوية', color: '#7C3AED', action: () => openCamera('id')},
      {icon: 'passport', label: 'جواز سفر', color: '#DB2777', action: () => openCamera('passport')},
      {icon: 'book', label: 'مسح كتاب', color: '#EA580C', action: () => openCamera('book')},
      {icon: 'board', label: 'شرائح / سبورة', color: '#0891B2', action: () => openCamera('document', undefined, false, {preset: 'slides'})},
      {icon: 'clock', label: 'طابع زمني', color: '#B8860B', action: () => openCamera('document', undefined, false, {preset: 'timestamp'})},
      {icon: 'text', label: 'استخراج نص', color: '#16A34A', action: () => openCamera('document', undefined, false, {after: 'ocr'})},
      {icon: 'file', label: 'مسح إلى PDF', color: '#E5484D', action: () => openCamera('document', undefined, false, {after: 'pdf'})},
      {icon: 'word', label: 'مسح إلى Word', color: '#1D4ED8', action: () => openCamera('document', undefined, false, {after: 'word'})},
      {icon: 'barcode', label: 'مسح كود QR', color: '#475569', action: () => openCamera('qr')},
      {icon: 'wand', label: 'ماسح ML Kit', color: '#0F766E', action: () => setScanSheet(true)},
    ],
    import: [
      {icon: 'image', label: 'استيراد صور', color: '#2563EB', action: () => doImport()},
      {icon: 'file', label: 'استيراد PDF', color: '#E5484D', action: () => doImportPdf()},
      {icon: 'id', label: 'بطاقة من صور', color: '#7C3AED', action: () => doImportMode('id')},
      {icon: 'book', label: 'كتاب من صور', color: '#EA580C', action: () => doImportMode('book')},
      {icon: 'passport', label: 'جواز من صورة', color: '#DB2777', action: () => doImportMode('passport')},
      {icon: 'text', label: 'نص من صورة', color: '#16A34A', action: () => ocrFromImages()},
      {icon: 'barcode', label: 'QR من صورة', color: '#0891B2', action: () => qrFromImage()},
    ],
    convert: [
      {icon: 'word', label: 'إلى Word', color: '#1D4ED8', action: () => pickDocForTool('word')},
      {icon: 'file', label: 'إلى PDF', color: '#E5484D', action: () => pickDocForTool('pdf')},
      {icon: 'image', label: 'PDF إلى صور', color: '#2563EB', action: () => pdfToImages()},
      {icon: 'long', label: 'صورة طويلة', color: '#7C3AED', action: () => pickDocForTool('long')},
      {icon: 'image', label: 'صور منفصلة', color: '#0891B2', action: () => pickDocForTool('images')},
      {icon: 'layers', label: 'PDF منفصلة', color: '#DB2777', action: () => pickDocForTool('separate')},
      {icon: 'text', label: 'إلى TXT', color: '#16A34A', action: () => pickDocForTool('txt')},
      {icon: 'archive', label: 'ZIP شامل', color: '#B8860B', action: () => pickDocForTool('zip')},
    ],
    edit: [
      {icon: 'signature', label: 'توقيع', color: '#1D4ED8', action: () => pickDocForTool('sign')},
      {icon: 'layers', label: 'علامة مائية', color: '#7C3AED', action: () => pickDocForTool('watermark')},
      {icon: 'merge', label: 'دمج مستندات', color: '#0B9B7E', action: () => {
        if (docs.length < 2) { showToast('محتاج مستندين على الأقل للدمج'); return; }
        setMergePicker(true);
      }},
      {icon: 'extract', label: 'استخراج صفحات', color: '#EA580C', action: () => pickDocForTool('extract')},
      {icon: 'reorder', label: 'إعادة ترتيب', color: '#0891B2', action: () => pickDocForTool('reorder')},
      {icon: 'compress', label: 'ضغط PDF', color: '#E5484D', action: () => pickDocForTool('compress')},
      {icon: 'print', label: 'طباعة', color: '#475569', action: () => pickDocForTool('print')},
      {icon: 'wand', label: 'فلاتر وتحسين', color: '#DB2777', action: () => pickDocForTool('filter')},
      {icon: 'crop', label: 'تعديل القص', color: '#16A34A', action: () => pickDocForTool('crop')},
      {icon: 'edit', label: 'إعادة تسمية', color: '#B8860B', action: () => pickDocForTool('rename')},
    ],
    util: [
      {icon: 'barcode', label: 'مسح كود QR', color: '#0891B2', action: () => openCamera('qr')},
      {icon: 'text', label: 'استخراج نص', color: '#16A34A', action: () => pickDocForTool('ocr')},
      {icon: 'wand', label: 'تسمية ذكية', color: '#7C3AED', action: () => pickDocForTool('smartname')},
      {icon: 'image', label: 'حفظ بالمعرض', color: '#2563EB', action: () => pickDocForTool('gallery')},
      {icon: 'copy', label: 'نسخ مستند', color: '#EA580C', action: () => pickDocForTool('duplicate')},
      {icon: 'star', label: 'مفضلة', color: '#F59E0B', action: () => pickDocForTool('favorite')},
      {icon: 'folder', label: 'المجلدات', color: '#0B9B7E', action: () => setScreen('folders')},
      {icon: 'lock', label: 'قفل التطبيق', color: '#475569', action: () => setScreen('settings')},
      {icon: 'refresh', label: 'التحديثات', color: '#DB2777', action: () => checkForUpdates(true)},
      {icon: 'scan', label: 'مسح بسيط', color: '#16A34A', action: () => simpleScan()},
      {icon: 'print', label: 'سكانر شبكي eSCL', color: '#0F766E', action: () => { setSyncSheet('escl'); refreshSyncInfo(); }},
      {icon: 'share', label: 'مزامنة WebDAV', color: '#2563EB', action: () => { setSyncSheet('webdav'); refreshSyncInfo(); }},
      {icon: 'folder', label: 'Inbox والحفظ التلقائي', color: '#B8860B', action: () => { setSyncSheet('folder'); refreshSyncInfo(); }},
      {icon: 'text', label: 'مراجعة وتصحيح OCR', color: '#DB2777', action: () => pickDocForTool('ocrfix')},
      {icon: 'lock', label: 'PDF بكلمة مرور', color: '#7C3AED', action: () => pickDocForTool('pdfpass')},
    ],
  };

  const renderTools = () => (
    <View style={{flex: 1}}>
      <View style={{paddingHorizontal: 16, paddingTop: 18}}>
        <Text style={s.screenTitle}>الأدوات</Text>
        <Text style={s.screenSub}>كل الأدوات تعمل محليًا على جهازك بدون حساب</Text>
      </View>
      <ScrollView horizontal showsHorizontalScrollIndicator={false} style={s.chipsBar} contentContainerStyle={s.chipsContent}>
        {TOOL_TABS.map(tab => (
          <Chip key={tab.key} label={tab.label} active={toolTab === tab.key} onPress={() => setToolTab(tab.key)} />
        ))}
      </ScrollView>
      <ScrollView style={{flex: 1}} contentContainerStyle={{padding: 14, paddingBottom: 150}} showsVerticalScrollIndicator={false}>
        <View style={s.toolGridCard}>
          {(TOOLS_BY_TAB[toolTab] || []).map(tool => (
            <Pressable key={tool.label} onPress={tool.action}
              style={({pressed}) => [s.toolGridItem, pressed && {opacity: 0.65}]}>
              <View style={[s.circleIcon, {backgroundColor: tool.color}]}>
                <Icon name={tool.icon} size={25} color="#fff" sw={1.9} />
              </View>
              <Text style={s.toolGridLabel} numberOfLines={2}>{tool.label}</Text>
            </Pressable>
          ))}
        </View>
        <View style={[s.infoCard, {marginTop: 14}]}>
          <Text style={s.infoTitle}>ملحوظة</Text>
          <Text style={s.infoText}>
            أدوات التحويل والتحرير تطلب اختيار المستند أولًا. استخراج النص يدعم العربية والإنجليزية على الجهاز.
          </Text>
        </View>
      </ScrollView>
    </View>
  );


  const smartRename = async (doc: Doc) => {
    setBusy('جارٍ قراءة أول صفحة…');
    try {
      const text: string = await Native.ocr(doc.pages[0], ocrLang);
      const line = text.split('\n').map(x => x.trim()).filter(x => x.length >= 3)[0];
      setBusy('');
      if (line) {
        updateDoc(doc.id, {title: line.slice(0, 48)});
        showToast('تمت التسمية الذكية من النص');
      } else { showToast('لم يُعثر على نص واضح للتسمية'); }
    } catch (e) { setBusy(''); showToast('تعذرت القراءة الذكية'); }
  };

  const renderDoc = () => {
    if (!current) return null;
    const doc = current;
    const primaryActions: {icon: string; label: string; color: string; action: () => void}[] = [
      {icon: 'plus', label: 'إضافة', color: '#0B9B7E', action: () => openCamera('document', doc)},
      {icon: 'edit', label: 'تحرير', color: '#2563EB', action: () => { setPageIdx(0); setScreen('edit'); }},
      {icon: 'share', label: 'مشاركة', color: '#E5484D', action: () => { setShareQuality(pdfQuality); setShareDoc(doc); }},
      {icon: 'word', label: 'إلى Word', color: '#1D4ED8', action: () => shareWordDoc(doc)},
      {icon: 'signature', label: 'توقيع', color: '#7C3AED', action: () => goEditTool(doc, 'signature')},
    ];
    return (
      <View style={{flex: 1}}>
        <View style={s.subHeader}>
          <Pressable style={s.iconBtn} onPress={() => setScreen('documents')}>
            <Icon name="back" size={20} color={t.text} />
          </Pressable>
          <View style={{flex: 1, minWidth: 0}}>
            <Text style={s.subHeaderTitle} numberOfLines={1}>{doc.title}</Text>
            <Text style={s.docMeta} numberOfLines={1}>{doc.pages.length} صفحة • {fmtDate(doc.updatedAt)} • {doc.folder}</Text>
          </View>
          <Pressable style={s.iconBtn} onPress={() => { setRenameDoc(doc); setRenameText(doc.title); }}>
            <Icon name="edit" size={19} color={t.text} />
          </Pressable>
          <Pressable style={s.iconBtn} onPress={() => updateDoc(doc.id, {favorite: !doc.favorite})}>
            <Icon name="star" size={20} color={doc.favorite ? '#FFB020' : t.sub} />
          </Pressable>
        </View>

        <View style={s.docPrimaryBar}>
          {primaryActions.map(a => (
            <Pressable key={a.label} onPress={a.action}
              style={({pressed}) => [s.docPrimaryItem, pressed && {opacity: 0.65}]}>
              <View style={[s.circleIconSmall, {backgroundColor: a.color}]}>
                <Icon name={a.icon} size={21} color="#fff" sw={2} />
              </View>
              <Text style={s.docPrimaryLabel} numberOfLines={1}>{a.label}</Text>
            </Pressable>
          ))}
        </View>

        <ScrollView horizontal showsHorizontalScrollIndicator={false} style={s.chipsBar} contentContainerStyle={s.chipsContent}>
          {folders.filter(f => f !== 'الكل').map(f => (
            <Chip key={f} label={f} active={doc.folder === f}
              onPress={() => { updateDoc(doc.id, {folder: f}); showToast(`نُقل إلى ${f}`); }} />
          ))}
        </ScrollView>

        <FlatList
          style={{flex: 1}}
          data={doc.pages}
          numColumns={2}
          keyExtractor={(pg, i) => pg + i}
          contentContainerStyle={{padding: 14, paddingBottom: 18}}
          columnWrapperStyle={{gap: 12}}
          renderItem={({item, index}) => (
            <Pressable
              style={({pressed}) => [s.pageCard, pressed && {transform: [{scale: 0.98}]}]}
              onPress={() => { setPageIdx(index); setScreen('edit'); }}>
              <Image source={{uri: 'file://' + item}} style={s.pageThumb} resizeMode="cover" />
              <View style={s.pageNum}><Text style={s.pageNumText}>{index + 1}</Text></View>
              <View style={{position: 'absolute', bottom: 14, right: 14, flexDirection: 'row', gap: 6}}>
                <Pressable style={[s.pageNum, {position: 'relative', bottom: 0, left: 0, backgroundColor: 'rgba(8,31,27,0.82)'}]}
                  onPress={() => movePage(doc, index, 1)}><Text style={s.pageNumText}>›</Text></Pressable>
                <Pressable style={[s.pageNum, {position: 'relative', bottom: 0, left: 0, backgroundColor: 'rgba(8,31,27,0.82)'}]}
                  onPress={() => movePage(doc, index, -1)}><Text style={s.pageNumText}>‹</Text></Pressable>
              </View>
            </Pressable>
          )}
          ListFooterComponent={(
            <Pressable onPress={() => openCamera('document', doc)}
              style={{borderWidth: 1.5, borderColor: t.primary, borderStyle: 'dashed', borderRadius: 20,
                paddingVertical: 18, alignItems: 'center', gap: 6, marginTop: 2}}>
              <Icon name="plus" size={24} color={t.primaryDark} />
              <Text style={{color: t.primaryDark, fontWeight: '900'}}>إضافة صفحة</Text>
            </Pressable>
          )}
        />

        <ScrollView horizontal showsHorizontalScrollIndicator={false} style={s.docActionsScroll}
          contentContainerStyle={s.docActionsRow}>
          <ToolBtn icon="download" label="تصدير" onPress={() => openExport(doc, 'pdf')} />
          <ToolBtn icon="text" label="استخراج نص" onPress={() => ocrWholeDoc(doc)} />
          <ToolBtn icon="checkSquare" label="تصحيح OCR" onPress={() => openOcrFix(doc)} />
          <ToolBtn icon="grid" label="جدول Excel" onPress={() => exportTableExcel(doc)} />
          <ToolBtn icon="id" label="قراءة MRZ" onPress={() => readDocMrz(doc)} />
          <ToolBtn icon="share" label="رفع WebDAV" onPress={() => davUploadDoc(doc)} />
          <ToolBtn icon="image" label="استيراد" onPress={() => doImport(doc)} />
          <ToolBtn icon="extract" label="استخراج صفحات" onPress={() => { setExtractDoc(doc); setExtractSel([]); }} />
          <ToolBtn icon="reorder" label="إعادة ترتيب" onPress={() => setReorderDocId(doc.id)} />
          <ToolBtn icon="layers" label="علامة مائية" onPress={() => goEditTool(doc, 'watermark')} />
          <ToolBtn icon="compress" label="ضغط" onPress={() => sharePdfQuality(doc, 'small')} />
          <ToolBtn icon="print" label="طباعة" onPress={() => printDoc(doc)} />
          <ToolBtn icon="wand" label="تسمية ذكية" onPress={() => smartRename(doc)} />
          <ToolBtn icon="copy" label="نسخ المستند" onPress={() => duplicateDoc(doc)} />
          <ToolBtn icon="split" label="تقسيم هنا" onPress={() => splitDocAt(doc, Math.ceil(doc.pages.length / 2))} />
          <ToolBtn icon="trash" label="حذف" danger onPress={() => deleteDoc(doc)} />
        </ScrollView>
      </View>
    );
  };

  const replacePage = async (doc: Doc, idx: number, newCachePath: string) => {
    const stored: string[] = await Native.storePages(doc.id, [newCachePath]);
    const pages = [...doc.pages];
    const old = pages[idx];
    pages[idx] = stored[0];
    updateDoc(doc.id, {pages});
    // تراجع: نحتفظ بالصفحة السابقة بدل حذفها
    setUndoStack(prev => [...prev.slice(-9), {docId: doc.id, idx, path: old}]);
  };
  const undoLastEdit = () => {
    const last = undoStack[undoStack.length - 1];
    if (!last || !current || last.docId !== current.id) { showToast('لا يوجد تعديل للتراجع عنه'); return; }
    const pages = [...current.pages];
    const replaced = pages[last.idx];
    pages[last.idx] = last.path;
    updateDoc(current.id, {pages});
    setUndoStack(prev => prev.slice(0, -1));
    Native.deleteFile(replaced).catch(() => {});
    showToast('تم التراجع');
  };
  const cropSourcePath = (doc: Doc | null, idx: number) =>
    doc?.pageMeta?.[idx]?.original || doc?.pages[idx] || '';
  const openCrop = async (pathOverride?: string) => {
    setShowCrop(true);
    const meta = current?.pageMeta?.[pageIdx];
    const target = pathOverride || cropSourcePath(current, pageIdx);
    if (!target) return;
    if (!pathOverride && meta?.corners?.length === 8) {
      const c = meta.corners;
      setCorners([[c[0],c[1]],[c[2],c[3]],[c[4],c[5]],[c[6],c[7]]]);
      return;
    }
    try {
      const r = await Native.detectCorners(target);
      const c = r?.corners;
      if (Array.isArray(c) && c.length === 8) {
        setCorners([[c[0],c[1]],[c[2],c[3]],[c[4],c[5]],[c[6],c[7]]]);
        if (r.detected) showToast('تم كشف حواف المستند — عدّل الزوايا بدقة');
      }
    } catch (e) {}
  };
  const refreshEnhancePreview = async (mode: string, strength: number) => {
    if (!current) return;
    if (mode === 'original') { setEnhancePreviewPath(null); return; }
    try {
      const out: string = await Native.enhancePreview(current.pages[pageIdx], mode, strength / 100);
      setEnhancePreviewPath(out);
    } catch (e) {}
  };

  const renderEdit = () => {
    if (!current) return null;
    const doc = current;
    const path = doc.pages[pageIdx];
    if (!path) return null;
    const applyFilter = async (f: Filter) => {
      const modeMap: Record<string, string> = {magic: 'shadow', enhance: 'natural', document: 'document', bw: 'bw', gray: 'gray', photo: 'photo', vivid: 'photo', original: 'original'};
      if (modeMap[f]) {
        setEnhanceMode(modeMap[f]); setShowBefore(false); setShowEnhance(true);
        refreshEnhancePreview(modeMap[f], enhanceStrength);
        return;
      }
      setBusy('جارٍ تطبيق الفلتر…');
      try {
        const out: string = await Native.applyFilter(path, f);
        await replacePage(doc, pageIdx, out);
        showToast('تم تطبيق الفلتر — تقدر تتراجع');
      } catch (e: any) { Alert.alert('تعذر الفلتر', String(e?.message || e)); }
      finally { setBusy(''); }
    };
    const rotate = async (deg: number) => {
      setBusy('جارٍ التدوير…');
      try {
        const out: string = await Native.rotate(path, deg);
        await replacePage(doc, pageIdx, out);
      } catch (e: any) { Alert.alert('تعذر التدوير', String(e?.message || e)); }
      finally { setBusy(''); }
    };
    const runOcr = async () => {
      setBusy('جارٍ استخراج النص…');
      try {
        const text: string = await Native.ocr(path, ocrLang);
        setBusy('');
        setOcrText(text?.trim() ? text : 'لم يُعثر على نص واضح في هذه الصفحة.');
      } catch (e: any) { setBusy(''); Alert.alert('تعذر استخراج النص', String(e?.message || e)); }
    };
    return (
      <View style={{flex: 1, backgroundColor: t.bg}}>
        <View style={s.subHeader}>
          <Pressable style={s.iconBtn} onPress={() => setScreen('doc')}>
            <Icon name="back" size={20} color={t.text} />
          </Pressable>
          <View style={{flex: 1}}>
            <Text style={s.subHeaderTitle}>تحرير الصفحة {pageIdx + 1} من {doc.pages.length}</Text>
            <Text style={s.docMeta}>مقصوصة تلقائيًا بتصحيح المنظور</Text>
          </View>
          <Pressable style={s.iconBtn} onPress={() => setPageIdx(Math.max(0, pageIdx - 1))}>
            <Text style={{color: t.text, fontSize: 18, fontWeight: '700'}}>‹</Text>
          </Pressable>
          <Pressable style={s.iconBtn} onPress={() => setPageIdx(Math.min(doc.pages.length - 1, pageIdx + 1))}>
            <Text style={{color: t.text, fontSize: 18, fontWeight: '700'}}>›</Text>
          </Pressable>
        </View>

        <View style={s.editImageWrap}>
          <Image source={{uri: 'file://' + path}} style={s.editImage} resizeMode="contain" />
        </View>

        <ScrollView horizontal showsHorizontalScrollIndicator={false} contentContainerStyle={s.filterRow}>
          {FILTERS.map(f => (
            <Pressable key={f.key} style={s.filterCard} onPress={() => applyFilter(f.key)}>
              <Image source={{uri: 'file://' + path}} style={s.filterThumb} resizeMode="cover" />
              <Text style={s.filterLabel}>{f.label}</Text>
              <Text style={s.filterHint}>{f.hint}</Text>
            </Pressable>
          ))}
        </ScrollView>

        <ScrollView horizontal showsHorizontalScrollIndicator={false} style={s.docActionsScroll}
          contentContainerStyle={s.docActionsRow}>
          <ToolBtn icon="rotateR" label="تدوير" onPress={() => rotate(90)} />
          <ToolBtn icon="rotateL" label="عكس" onPress={() => rotate(-90)} />
          <ToolBtn icon="text" label="استخراج نص" onPress={runOcr} />
          <ToolBtn icon="eye" label="فهم بصري ذكي" onPress={() => openVision(path)} />
          <ToolBtn icon="download" label="حفظ بالمعرض" onPress={async () => {
            try { await Native.saveToGallery(path); showToast('حُفظت الصورة في المعرض'); }
            catch (e: any) { Alert.alert('تعذر الحفظ', String(e?.message || e)); }
          }} />
          <ToolBtn icon="share" label="مشاركة JPG" onPress={() => Native.shareFile(path, 'image/jpeg').catch(() => {})} />
          <ToolBtn icon="sliders" label="ضبط احترافي" onPress={() => setShowAdjust(true)} />
          <ToolBtn icon="crop" label="تعديل القص" onPress={() => openCrop()} />
          <ToolBtn icon="wand" label="تحسين بريميوم" onPress={() => { setShowEnhance(true); setShowBefore(false); refreshEnhancePreview(enhanceMode, enhanceStrength); }} />
          <ToolBtn icon="book" label="فك انحناء" onPress={async () => {
            setBusy('جارٍ فك انحناء الصفحة…');
            try {
              const out: string = await Native.dewarpPage(path);
              await replacePage(doc, pageIdx, out);
              showToast('تم فك الانحناء — تقدر تتراجع');
            } catch (e: any) {
              Alert.alert('تعذر فك الانحناء — الصفحة كما هي', String(e?.message || e));
            }
            finally { setBusy(''); }
          }} />
          <ToolBtn icon="wand" label="ظل ذكي AI" onPress={async () => {
            setBusy('جارٍ إزالة الظل بالذكاء الاصطناعي…');
            try {
              const out: string = await Native.aiShadow(path, 1);
              await replacePage(doc, pageIdx, out);
              showToast('تمت إزالة الظل — تقدر تتراجع');
            } catch (e) { showToast('تعذرت إزالة الظل — الصفحة كما هي'); }
            finally { setBusy(''); }
          }} />
          <ToolBtn icon="wand" label="محو ذكي" onPress={() => { setEraseRect(null); setEraser({path, onDone: async (out: string) => { await replacePage(doc, pageIdx, out); showToast('تم المحو — تقدر تتراجع'); }}); }} />
          <ToolBtn icon="rotateL" label="تراجع" onPress={undoLastEdit} />
          <ToolBtn icon="flip" label="قلب أفقي" onPress={async () => {
            const out: string = await Native.transformImage(path, 0, true, false, 0, 0, 0, 0);
            await replacePage(doc, pageIdx, out);
          }} />
          <ToolBtn icon="signature" label="توقيع" onPress={() => { setDrawTarget('doc'); setStrokes([]); setDrawMode('signature'); }} />
          <ToolBtn icon="edit" label="رسم وتعليق" onPress={() => { setDrawTarget('doc'); setStrokes([]); setDrawMode('drawing'); }} />
          <ToolBtn icon="layers" label="علامة مائية" onPress={() => { setDrawTarget('doc'); setWatermarkText(defaultWatermark); setShowWatermark(true); }} />
          <ToolBtn icon="trash" label="حذف الصفحة" danger onPress={() => {
            Alert.alert('حذف الصفحة', 'سيتم حذف هذه الصفحة من المستند.', [
              {text: 'إلغاء', style: 'cancel'},
              {text: 'حذف', style: 'destructive', onPress: async () => {
                const pages = doc.pages.filter((_, i) => i !== pageIdx);
                await Native.deleteFile(path).catch(() => {});
                if (pages.length === 0) { deleteDoc(doc); return; }
                updateDoc(doc.id, {pages});
                setPageIdx(Math.max(0, pageIdx - 1));
                setScreen('doc');
              }},
            ]);
          }} />
        </ScrollView>
      </View>
    );
  };

  const renderReview = () => {
    const pg = camPages[camSel];
    const reviewTools: {icon: string; label: string; group: string; danger?: boolean; action: () => void}[] = [
      {icon: 'camera', label: 'إعادة التقاط', group: 'تحرير الصفحة', action: () => openCamera(camMode, undefined, false, {reviewReturn: {kind: 'retake', index: camSel}})},
      {icon: 'rotateR', label: 'تدوير', group: 'تحرير الصفحة', action: rotateReviewPage},
      {icon: 'crop', label: 'تعديل القص', group: 'تحرير الصفحة', action: async () => {
        if (pg?.corners?.length === 8) {
          setCorners([[pg.corners[0],pg.corners[1]],[pg.corners[2],pg.corners[3]],[pg.corners[4],pg.corners[5]],[pg.corners[6],pg.corners[7]]]);
        } else if (pg) {
          try {
            const r = await Native.detectCorners(pg.originalPath || pg.path);
            const c = r?.corners;
            if (Array.isArray(c) && c.length === 8) setCorners([[c[0],c[1]],[c[2],c[3]],[c[4],c[5]],[c[6],c[7]]]);
          } catch (e) {}
        }
        setCamCrop(true);
      }},
      {icon: 'wand', label: 'فك انحناء', group: 'تحرير الصفحة', action: async () => {
        if (!pg || camBusy) return;
        setCamBusy(true);
        try {
          const base: string = await Native.dewarpPage(pg.basePath || pg.path);
          const updated = await applyReviewFilterTo({...pg, basePath: base, corners: []}, pg.filter || 'original');
          setCamPages(prev => prev.map((x, i) => i === camSel ? updated : x));
          showToast('تم فك انحناء الصفحة');
        } catch (e: any) {
          Alert.alert('تعذر فك الانحناء — الصفحة كما هي', String(e?.message || e));
        }
        finally { setCamBusy(false); }
      }},
      {icon: 'wand', label: 'ظل ذكي AI', group: 'تحرير الصفحة', action: async () => {
        if (!pg || camBusy) return; setCamBusy(true);
        try {
          const base: string = await Native.aiShadow(pg.basePath || pg.path, 1);
          const updated = await applyReviewFilterTo({...pg, basePath: base}, pg.filter || 'original');
          setCamPages(prev => prev.map((x, i) => i === camSel ? updated : x));
          showToast('تمت إزالة الظل بالذكاء الاصطناعي');
        } catch (e) { showToast('تعذرت إزالة الظل — الصفحة كما هي'); }
        finally { setCamBusy(false); }
      }},
      {icon: 'wand', label: 'محو ذكي', group: 'تحرير الصفحة', action: () => {
        if (!pg) return;
        const target = pg;
        setEraseRect(null);
        setEraser({path: target.basePath || target.path, onDone: async (base: string) => {
          const updated = await applyReviewFilterTo({...target, basePath: base}, target.filter || 'original');
          setCamPages(prev => prev.map((x, i) => i === camSel ? updated : x));
          showToast('تم المحو الذكي');
        }});
      }},
      {icon: 'text', label: 'استخراج نص', group: 'نص وتوقيع', action: ocrReviewPage},
      {icon: 'eye', label: 'فهم بصري ذكي', group: 'نص وتوقيع', action: () => { if (pg) openVision(pg.path); }},
      {icon: 'signature', label: 'توقيع', group: 'نص وتوقيع', action: () => { setDrawTarget('review'); setStrokes([]); setDrawMode('signature'); }},
      {icon: 'layers', label: 'علامة مائية', group: 'نص وتوقيع', action: () => { setDrawTarget('review'); setWatermarkText(defaultWatermark); setShowWatermark(true); }},
      {icon: 'grid', label: 'إدارة الصفحات', group: 'الصفحات', action: () => setShowManagePages(true)},
      {icon: 'trash', label: 'حذف صفحة', group: 'الصفحات', danger: true, action: () => deleteReviewPage(camSel)},
      {icon: 'wand', label: 'تحسين ذكي', group: 'تحرير الصفحة', action: () => applyReviewFilter('magic')},
      {icon: 'flip', label: 'قلب أفقي', group: 'تحرير الصفحة', action: async () => {
        if (!pg || camBusy) return; setCamBusy(true);
        try {
          const base: string = await Native.transformImage(pg.basePath || pg.path, 0, true, false, 0, 0, 0, 0);
          const updated = await applyReviewFilterTo({...pg, basePath: base}, pg.filter || 'original');
          setCamPages(prev => prev.map((x, i) => i === camSel ? updated : x));
        } catch (e) { showToast('تعذر القلب — الصفحة كما هي'); }
        finally { setCamBusy(false); }
      }},
      {icon: 'copy', label: 'تكرار صفحة', group: 'الصفحات', action: () => {
        if (!pg) return;
        setCamPages(prev => [...prev.slice(0, camSel + 1), {...pg}, ...prev.slice(camSel + 1)]);
        showToast('اتكررت الصفحة');
      }},
      {icon: 'share', label: 'مشاركة JPG', group: 'تصدير', action: () => { if (pg) Native.shareFile(pg.path, 'image/jpeg').catch(() => {}); }},
      {icon: 'download', label: 'حفظ بالمعرض', group: 'تصدير', action: async () => {
        if (!pg) return;
        try { await Native.saveToGallery(pg.path); showToast('حُفظت الصورة في المعرض'); }
        catch (e: any) { Alert.alert('تعذر الحفظ', String(e?.message || e)); }
      }},
    ];
    return (
      <View style={{flex: 1, backgroundColor: t.bg}}>
        <View style={s.subHeader}>
          <Pressable style={s.iconBtn} onPress={discardReview}>
            <Icon name="x" size={19} color={t.text} />
          </Pressable>
          <TextInput
            value={reviewTitle} onChangeText={setReviewTitle}
            placeholder="عنوان المستند" placeholderTextColor={t.sub}
            style={[s.reviewTitleInput, {color: t.text, backgroundColor: t.card, borderColor: t.line}]}
            returnKeyType="done" />
          <Pressable onPress={() => setShowAddSheet(true)}
            style={{flexDirection: 'row', alignItems: 'center', gap: 5, backgroundColor: t.primary,
              borderRadius: 999, paddingHorizontal: 15, paddingVertical: 10}}>
            <Icon name="plus" size={17} color="#fff" sw={2.6} />
            <Text style={{color: '#fff', fontWeight: '900', fontSize: 13.5}}>إضافة</Text>
          </Pressable>
        </View>

        <ScrollView style={{flex: 1}} contentContainerStyle={{paddingBottom: 16}} showsVerticalScrollIndicator={false}>
          <View style={{flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', paddingHorizontal: 16, paddingBottom: 8}}>
            <Text style={{color: t.sub, fontWeight: '800', fontSize: 13}}>
              {reviewAppendId ? 'إضافة صفحات لمستند موجود' : 'مراجعة قبل الحفظ'}
            </Text>
            <View style={{flexDirection: 'row', alignItems: 'center', gap: 8}}>
              <Pressable style={s.iconBtn} disabled={camSel <= 0}
                onPress={() => setCamSel(Math.max(0, camSel - 1))}>
                <Text style={{color: camSel <= 0 ? t.line : t.text, fontSize: 18, fontWeight: '700'}}>‹</Text>
              </Pressable>
              <Text style={{color: t.text, fontWeight: '900', fontSize: 14, minWidth: 44, textAlign: 'center'}}>
                {camPages.length ? camSel + 1 : 0} / {camPages.length}
              </Text>
              <Pressable style={s.iconBtn} disabled={camSel >= camPages.length - 1}
                onPress={() => setCamSel(Math.min(camPages.length - 1, camSel + 1))}>
                <Text style={{color: camSel >= camPages.length - 1 ? t.line : t.text, fontSize: 18, fontWeight: '700'}}>›</Text>
              </Pressable>
            </View>
          </View>

          {pg ? (
            <View style={[s.editImageWrap, {flex: 0, height: Math.max(320, H * 0.46), marginVertical: 0}]}>
              <Image source={{uri: 'file://' + pg.path}} style={s.editImage} resizeMode="contain" />
              <View pointerEvents="none" style={{position: 'absolute', top: 10, start: 10, backgroundColor: 'rgba(0,0,0,0.55)', borderRadius: 999, paddingHorizontal: 11, paddingVertical: 5}}>
                <Text style={{color: '#fff', fontWeight: '900', fontSize: 12}}>صفحة {camSel + 1} من {camPages.length}</Text>
              </View>
              {camBusy ? (
                <View style={{position: 'absolute', top: 0, start: 0, end: 0, bottom: 0,
                  backgroundColor: 'rgba(0,0,0,0.30)', alignItems: 'center', justifyContent: 'center'}}>
                  <ActivityIndicator size="large" color="#fff" />
                </View>
              ) : null}
            </View>
          ) : null}

          <ScrollView horizontal showsHorizontalScrollIndicator={false}
            contentContainerStyle={{gap: 9, paddingHorizontal: 16, paddingTop: 12, paddingBottom: 4}}>
            {camPages.map((page, i) => (
              <Pressable key={page.path + i} onPress={() => setCamSel(i)} style={{alignItems: 'center'}}>
                <Image source={{uri: 'file://' + page.path}} resizeMode="cover"
                  style={{width: 52, height: 68, borderRadius: 10, borderWidth: i === camSel ? 3 : 1,
                    borderColor: i === camSel ? t.primary : t.line, backgroundColor: t.chip}} />
                <Text style={{color: i === camSel ? t.primaryDark : t.sub, fontSize: 11, fontWeight: '900', marginTop: 3}}>{i + 1}</Text>
              </Pressable>
            ))}
            <Pressable onPress={() => setShowAddSheet(true)} style={{alignItems: 'center'}}>
              <View style={{width: 52, height: 68, borderRadius: 10, borderWidth: 1.5, borderColor: t.primary,
                borderStyle: 'dashed', alignItems: 'center', justifyContent: 'center'}}>
                <Icon name="plus" size={21} color={t.primaryDark} />
              </View>
              <Text style={{color: t.primaryDark, fontSize: 11, fontWeight: '900', marginTop: 3}}>صفحة</Text>
            </Pressable>
          </ScrollView>

          <View style={{flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', paddingHorizontal: 16, paddingTop: 10}}>
            <Text style={[s.sectionTitle, {fontSize: 15}]}>الفلاتر</Text>
            <Pressable onPress={() => setApplyAllFilters(v => !v)}
              style={{flexDirection: 'row', alignItems: 'center', gap: 7}}>
              <View style={{width: 22, height: 22, borderRadius: 7, alignItems: 'center', justifyContent: 'center',
                backgroundColor: applyAllFilters ? t.primary : 'transparent',
                borderWidth: 1.5, borderColor: applyAllFilters ? t.primary : t.line}}>
                {applyAllFilters ? <Icon name="check" size={13} color="#fff" sw={3.2} /> : null}
              </View>
              <Text style={{color: t.text, fontWeight: '800', fontSize: 13}}>تطبيق على كل الصفحات</Text>
            </Pressable>
          </View>
          <ScrollView horizontal showsHorizontalScrollIndicator={false} contentContainerStyle={s.filterRow}>
            {REVIEW_FILTERS.map(f => {
              const active = (pg?.filter || 'original') === f.key;
              return (
                <Pressable key={f.key} style={s.filterCard} onPress={() => applyReviewFilter(f.key)}>
                  <View>
                    {pg ? <Image source={{uri: 'file://' + (pg.basePath || pg.path)}} style={[s.filterThumb, active && {borderColor: t.primary, borderWidth: 3}]} resizeMode="cover" /> : null}
                    <View pointerEvents="none" style={{position: 'absolute', top: 0, start: 0, end: 0, bottom: 0,
                      borderRadius: 15, backgroundColor: f.tint}} />
                  </View>
                  <Text style={[s.filterLabel, active && {color: t.primaryDark}]} numberOfLines={1}>{f.label}</Text>
                </Pressable>
              );
            })}
          </ScrollView>

          {!reviewAppendId ? (
            <ScrollView horizontal showsHorizontalScrollIndicator={false} style={{flexGrow: 0}}
              contentContainerStyle={{paddingHorizontal: 16, gap: 8, paddingTop: 4}}>
              {folders.filter(f => f !== 'الكل').map(f => (
                <Chip key={f} label={f} active={reviewFolder === f} onPress={() => setReviewFolder(f)} />
              ))}
            </ScrollView>
          ) : null}

          {['تحرير الصفحة', 'نص وتوقيع', 'الصفحات', 'تصدير'].map(group => (
            <View key={group}>
              <Text style={[s.sectionTitle, {fontSize: 15, paddingHorizontal: 16, paddingTop: 12}]}>{group}</Text>
              <ScrollView horizontal showsHorizontalScrollIndicator={false}
                contentContainerStyle={{paddingHorizontal: 10, paddingTop: 6}}>
                {reviewTools.filter(tool => tool.group === group).map(tool => (
                  <ToolBtn key={tool.label} icon={tool.icon} label={tool.label} danger={tool.danger} onPress={tool.action} />
                ))}
              </ScrollView>
            </View>
          ))}
        </ScrollView>

        <View style={{paddingHorizontal: 16, paddingBottom: 18, paddingTop: 8,
          backgroundColor: t.card, borderTopWidth: 1, borderTopColor: t.line}}>
          <Pressable disabled={!camPages.length || camBusy} onPress={confirmReview}
            style={({pressed}) => ({
              flexDirection: 'row', alignItems: 'center', justifyContent: 'center', gap: 9,
              backgroundColor: camPages.length ? '#16A34A' : t.line,
              borderRadius: 999, paddingVertical: 16, opacity: pressed ? 0.85 : 1,
              shadowColor: '#16A34A', shadowOpacity: 0.4, shadowRadius: 14,
              shadowOffset: {width: 0, height: 6}, elevation: 6})}>
            {camBusy ? <ActivityIndicator color="#fff" /> : <Icon name="check" size={22} color="#fff" sw={2.8} />}
            <Text style={{color: '#fff', fontWeight: '900', fontSize: 16.5}}>
              تأكيد وحفظ ({camPages.length} {camPages.length === 1 ? 'صفحة' : 'صفحات'})
            </Text>
          </Pressable>
        </View>
      </View>
    );
  };

  const tabBtn = (key: Screen, icon: string, label: string) => {
    const active = screen === key
      || (key === 'documents' && (screen === 'doc' || screen === 'edit' || screen === 'folders'))
      || (key === 'account' && (screen === 'settings' || screen === 'about'));
    return (
      <Pressable style={s.tabBtn} android_ripple={{color: 'transparent'}} onPress={() => setScreen(key)}>
        <View style={[s.tabIconWrap, active && {backgroundColor: t.soft}]}>
          <Icon name={icon} size={22} color={active ? t.primaryDark : t.sub} sw={active ? 2.3 : 1.8} />
        </View>
        <Text style={[s.tabLabel, active && {color: t.primaryDark, fontWeight: '800'}]}>{label}</Text>
      </Pressable>
    );
  };

  return (
    <View style={[s.root, {direction: 'rtl'}]}>
      <StatusBar barStyle={screen === 'home' || darkMode ? 'light-content' : 'dark-content'} backgroundColor={screen === 'home' ? t.header : t.bg} />
      <Animated.View style={{flex: 1, opacity: fade, transform: [{translateY: fade.interpolate({inputRange: [0, 1], outputRange: [10, 0]})}]}}>
        {screen === 'home' && renderHome()}
        {screen === 'documents' && renderDocuments()}
        {screen === 'folders' && renderFolders()}
        {screen === 'settings' && renderSettings()}
        {screen === 'doc' && renderDoc()}
        {screen === 'edit' && renderEdit()}
        {screen === 'tools' && renderTools()}
        {screen === 'account' && renderAccount()}
        {screen === 'review' && renderReview()}
        {screen === 'about' && renderAbout()}
      </Animated.View>

      {(screen === 'home' || screen === 'documents' || screen === 'tools' || screen === 'account') && (
        <>
          <Animated.View style={[s.fabWrap, {transform: [{scale: fabScale}]}]}>
            <Pressable style={s.fab} onPress={() => openCamera('document')}
              onLongPress={() => setScanSheet(true)}>
              <GradientBg from={t.primary} to={t.primaryDark} />
              <Icon name="scan" size={31} color="#fff" sw={2.1} />
            </Pressable>
          </Animated.View>
        </>
      )}

      {screen !== 'doc' && screen !== 'edit' && screen !== 'review' ? (
        <View style={s.tabBar}>
          {tabBtn('home', 'home', 'رئيسية')}
          {tabBtn('documents', 'file', 'مستندات')}
          <View style={{width: 76}} />
          {tabBtn('tools', 'wand', 'أدوات')}
          {tabBtn('account', 'user', 'حسابي')}
        </View>
      ) : null}

      <Modal visible={showAddSheet} transparent animationType="slide" onRequestClose={() => setShowAddSheet(false)}>
        <Pressable style={s.sheetBackdrop} onPress={() => setShowAddSheet(false)}>
          <Pressable style={[s.sheet, {maxHeight: '80%'}]} onPress={() => {}}>
            <View style={s.sheetHandle} />
            <Text style={s.sheetTitle}>إضافة صفحة</Text>
            <Pressable style={s.sheetRow} onPress={() => {
              setShowAddSheet(false);
              openCamera(camMode, undefined, false, {reviewReturn: {kind: 'add'}});
            }}>
              <Icon name="camera" size={21} color={t.primaryDark} />
              <Text style={s.sheetRowText}>مسح صفحة جديدة بالكاميرا</Text>
            </Pressable>
            <Pressable style={s.sheetRow} onPress={() => {
              setShowAddSheet(false);
              openCamera('document', undefined, true, {reviewReturn: {kind: 'add'}});
            }}>
              <Icon name="layers" size={21} color={t.primaryDark} />
              <Text style={s.sheetRowText}>مسح متتابع Batch</Text>
            </Pressable>
            <Pressable style={s.sheetRow} onPress={() => importToReview('images')}>
              <Icon name="image" size={21} color={t.primaryDark} />
              <Text style={s.sheetRowText}>استيراد صور من المعرض</Text>
            </Pressable>
            <Pressable style={s.sheetRow} onPress={() => importToReview('pdf')}>
              <Icon name="file" size={21} color={t.primaryDark} />
              <Text style={s.sheetRowText}>استيراد صفحات من PDF</Text>
            </Pressable>
          </Pressable>
        </Pressable>
      </Modal>

      <Modal visible={showManagePages} transparent animationType="slide" onRequestClose={() => setShowManagePages(false)}>
        <View style={s.sheetBackdrop}>
          <View style={[s.sheet, {maxHeight: '92%'}]}>
            <View style={s.sheetHandle} />
            <Text style={s.sheetTitle}>إدارة الصفحات ({camPages.length})</Text>
            <ScrollView showsVerticalScrollIndicator={false}>
              <View style={{flexDirection: 'row', flexWrap: 'wrap', gap: 12}}>
                {camPages.map((page, i) => (
                  <View key={page.path + i} style={{width: (W - 40 - 24) / 3, alignItems: 'center'}}>
                    <Pressable onPress={() => { setCamSel(i); setShowManagePages(false); }}>
                      <Image source={{uri: 'file://' + page.path}} resizeMode="cover"
                        style={{width: (W - 40 - 24) / 3, height: ((W - 40 - 24) / 3) * 1.3, borderRadius: 12,
                          borderWidth: i === camSel ? 3 : 1, borderColor: i === camSel ? t.primary : t.line,
                          backgroundColor: t.chip}} />
                    </Pressable>
                    <Text style={{color: t.sub, fontWeight: '900', fontSize: 12, marginTop: 5}}>صفحة {i + 1}</Text>
                    <View style={{flexDirection: 'row', gap: 6, marginTop: 5}}>
                      <Pressable style={[s.iconBtn, {width: 34, height: 34}]} onPress={() => moveReviewPage(i, -1)}>
                        <Text style={{color: t.text, fontWeight: '900'}}>‹</Text>
                      </Pressable>
                      <Pressable style={[s.iconBtn, {width: 34, height: 34}]} onPress={() => moveReviewPage(i, 1)}>
                        <Text style={{color: t.text, fontWeight: '900'}}>›</Text>
                      </Pressable>
                      <Pressable style={[s.iconBtn, {width: 34, height: 34}]} onPress={() => deleteReviewPage(i)}>
                        <Icon name="trash" size={16} color={t.danger} />
                      </Pressable>
                    </View>
                  </View>
                ))}
              </View>
            </ScrollView>
            <Pressable style={[s.primaryBtn, {justifyContent: 'center'}]} onPress={() => setShowManagePages(false)}>
              <Icon name="check" size={19} color="#fff" />
              <Text style={s.primaryBtnText}>تمام</Text>
            </Pressable>
          </View>
        </View>
      </Modal>

      <Modal visible={!!shareDoc} transparent animationType="slide" onRequestClose={() => setShareDoc(null)}>
        <Pressable style={s.sheetBackdrop} onPress={() => setShareDoc(null)}>
          <Pressable style={[s.sheet, {maxHeight: '92%'}]} onPress={() => {}}>
            <View style={s.sheetHandle} />
            <Text style={s.sheetTitle} numberOfLines={1}>مشاركة «{shareDoc?.title}»</Text>
            <Text style={s.infoText}>الجودة والضغط</Text>
            <View style={{flexDirection: 'row', flexWrap: 'wrap', gap: 8, marginTop: 9, marginBottom: 6}}>
              {[['high', 'عالية'], ['medium', 'متوسطة'], ['small', 'مضغوطة']].map(([key, label]) => (
                <Chip key={key} label={label} active={shareQuality === key} onPress={() => setShareQuality(key)} />
              ))}
            </View>
            {shareDoc && (<>
              <Pressable style={s.sheetRow} onPress={() => { const d = shareDoc; setShareDoc(null); sharePdfQuality(d, shareQuality); }}>
                <Icon name="file" size={21} color="#E5484D" /><Text style={s.sheetRowText}>PDF واحد لكل الصفحات</Text>
              </Pressable>
              <Pressable style={s.sheetRow} onPress={() => { const d = shareDoc; setShareDoc(null); shareWordDoc(d); }}>
                <Icon name="word" size={21} color="#1D4ED8" /><Text style={s.sheetRowText}>Word (نص OCR + صور الصفحات)</Text>
              </Pressable>
              <Pressable style={s.sheetRow} onPress={() => { const d = shareDoc; setShareDoc(null); shareLongImage(d, shareQuality); }}>
                <Icon name="long" size={21} color="#7C3AED" /><Text style={s.sheetRowText}>صورة طويلة واحدة</Text>
              </Pressable>
              <Pressable style={s.sheetRow} onPress={() => { const d = shareDoc; setShareDoc(null); shareDocImages(d, shareQuality); }}>
                <Icon name="image" size={21} color="#2563EB" /><Text style={s.sheetRowText}>صور منفصلة JPG</Text>
              </Pressable>
              <Pressable style={s.sheetRow} onPress={() => { const d = shareDoc; setShareDoc(null); shareSeparatePdfs(d, shareQuality); }}>
                <Icon name="layers" size={21} color="#DB2777" /><Text style={s.sheetRowText}>PDF منفصل لكل صفحة</Text>
              </Pressable>
              <Pressable style={s.sheetRow} onPress={() => { const d = shareDoc; setShareDoc(null); openExport(d, 'zip', shareQuality); }}>
                <Icon name="archive" size={21} color="#B8860B" /><Text style={s.sheetRowText}>ZIP شامل (PDF + Word + صور)</Text>
              </Pressable>
            </>)}
          </Pressable>
        </Pressable>
      </Modal>

      <Modal visible={!!pickerTool} transparent animationType="slide" onRequestClose={() => setPickerTool(null)}>
        <View style={s.sheetBackdrop}>
          <View style={[s.sheet, {maxHeight: '88%'}]}>
            <View style={s.sheetHandle} />
            <Text style={s.sheetTitle}>اختر المستند</Text>
            <ScrollView showsVerticalScrollIndicator={false}>
              {[...docs].sort((a, b) => b.updatedAt - a.updatedAt).map(doc => (
                <Pressable key={doc.id} style={s.sheetRow} onPress={() => pickerTool && runDocTool(pickerTool, doc)}>
                  <Image source={{uri: 'file://' + doc.pages[0]}} resizeMode="cover"
                    style={{width: 40, height: 52, borderRadius: 8, backgroundColor: t.chip}} />
                  <View style={{flex: 1, minWidth: 0}}>
                    <Text style={[s.sheetRowText]} numberOfLines={1}>{doc.title}</Text>
                    <Text style={s.docMeta}>{doc.pages.length} صفحة • {fmtDate(doc.updatedAt)}</Text>
                  </View>
                  <Icon name="forward" size={17} color={t.sub} />
                </Pressable>
              ))}
            </ScrollView>
            <Pressable style={[s.ghostBtn, {marginTop: 12}]} onPress={() => setPickerTool(null)}>
              <Text style={{color: t.text, fontWeight: '800'}}>إلغاء</Text>
            </Pressable>
          </View>
        </View>
      </Modal>

      <Modal visible={!!extractDoc} transparent animationType="slide" onRequestClose={() => setExtractDoc(null)}>
        <View style={s.sheetBackdrop}>
          <View style={[s.sheet, {maxHeight: '92%'}]}>
            <View style={s.sheetHandle} />
            <Text style={s.sheetTitle}>استخراج صفحات — اختر الصفحات</Text>
            <ScrollView showsVerticalScrollIndicator={false}>
              <View style={{flexDirection: 'row', flexWrap: 'wrap', gap: 12}}>
                {extractDoc?.pages.map((pg, i) => {
                  const chosen = extractSel.includes(i);
                  return (
                    <Pressable key={pg + i} style={{width: (W - 40 - 24) / 3, alignItems: 'center'}}
                      onPress={() => setExtractSel(prev => chosen ? prev.filter(x => x !== i) : [...prev, i])}>
                      <View>
                        <Image source={{uri: 'file://' + pg}} resizeMode="cover"
                          style={{width: (W - 40 - 24) / 3, height: ((W - 40 - 24) / 3) * 1.3, borderRadius: 12,
                            borderWidth: chosen ? 3 : 1, borderColor: chosen ? t.primary : t.line,
                            backgroundColor: t.chip, opacity: chosen ? 1 : 0.75}} />
                        {chosen ? (
                          <View style={{position: 'absolute', top: 7, end: 7, width: 24, height: 24, borderRadius: 12,
                            backgroundColor: t.primary, alignItems: 'center', justifyContent: 'center'}}>
                            <Icon name="check" size={14} color="#fff" sw={3.2} />
                          </View>
                        ) : null}
                      </View>
                      <Text style={{color: chosen ? t.primaryDark : t.sub, fontWeight: '900', fontSize: 12, marginTop: 5}}>
                        صفحة {i + 1}
                      </Text>
                    </Pressable>
                  );
                })}
              </View>
            </ScrollView>
            <View style={{flexDirection: 'row', gap: 9, marginTop: 14}}>
              <Pressable style={[s.primaryBtn, {flex: 1, justifyContent: 'center', marginTop: 0}]} onPress={extractToDoc}>
                <Icon name="extract" size={18} color="#fff" />
                <Text style={s.primaryBtnText}>مستند جديد ({extractSel.length})</Text>
              </Pressable>
              <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={extractToPdf}>
                <Text style={{color: t.text, fontWeight: '900'}}>مشاركة PDF</Text>
              </Pressable>
            </View>
            <Pressable style={[s.ghostBtn, {marginTop: 9}]} onPress={() => setExtractDoc(null)}>
              <Text style={{color: t.text, fontWeight: '800'}}>إلغاء</Text>
            </Pressable>
          </View>
        </View>
      </Modal>

      <Modal visible={!!reorderDocId} transparent animationType="slide" onRequestClose={() => setReorderDocId(null)}>
        <View style={s.sheetBackdrop}>
          <View style={[s.sheet, {maxHeight: '92%'}]}>
            <View style={s.sheetHandle} />
            <Text style={s.sheetTitle}>إعادة ترتيب الصفحات</Text>
            <ScrollView showsVerticalScrollIndicator={false}>
              {docs.find(d => d.id === reorderDocId)?.pages.map((pg, i, arr) => {
                const doc = docs.find(d => d.id === reorderDocId);
                if (!doc) return null;
                return (
                  <View key={pg + i} style={s.sheetRow}>
                    <Image source={{uri: 'file://' + pg}} resizeMode="cover"
                      style={{width: 42, height: 55, borderRadius: 8, backgroundColor: t.chip}} />
                    <Text style={[s.sheetRowText, {flex: 1}]}>صفحة {i + 1} من {arr.length}</Text>
                    <Pressable style={s.iconBtn} disabled={i === 0} onPress={() => movePage(doc, i, -1)}>
                      <Text style={{color: i === 0 ? t.line : t.text, fontWeight: '900', fontSize: 17}}>‹</Text>
                    </Pressable>
                    <Pressable style={s.iconBtn} disabled={i === arr.length - 1} onPress={() => movePage(doc, i, 1)}>
                      <Text style={{color: i === arr.length - 1 ? t.line : t.text, fontWeight: '900', fontSize: 17}}>›</Text>
                    </Pressable>
                  </View>
                );
              })}
            </ScrollView>
            <Pressable style={[s.primaryBtn, {justifyContent: 'center'}]} onPress={() => setReorderDocId(null)}>
              <Icon name="check" size={19} color="#fff" />
              <Text style={s.primaryBtnText}>تمام</Text>
            </Pressable>
          </View>
        </View>
      </Modal>

      <Modal visible={mergePicker} transparent animationType="slide" onRequestClose={() => setMergePicker(false)}>
        <View style={s.sheetBackdrop}>
          <View style={[s.sheet, {maxHeight: '92%'}]}>
            <View style={s.sheetHandle} />
            <Text style={s.sheetTitle}>دمج مستندات — اختر مستندين أو أكثر</Text>
            <ScrollView showsVerticalScrollIndicator={false}>
              {[...docs].sort((a, b) => b.updatedAt - a.updatedAt).map(doc => {
                const chosen = selectedIds.includes(doc.id);
                return (
                  <Pressable key={doc.id} style={s.sheetRow}
                    onPress={() => setSelectedIds(prev => chosen ? prev.filter(id => id !== doc.id) : [...prev, doc.id])}>
                    <View style={{width: 24, height: 24, borderRadius: 7, alignItems: 'center', justifyContent: 'center',
                      backgroundColor: chosen ? t.primary : 'transparent',
                      borderWidth: 1.5, borderColor: chosen ? t.primary : t.line}}>
                      {chosen ? <Icon name="check" size={14} color="#fff" sw={3.2} /> : null}
                    </View>
                    <Image source={{uri: 'file://' + doc.pages[0]}} resizeMode="cover"
                      style={{width: 40, height: 52, borderRadius: 8, backgroundColor: t.chip}} />
                    <View style={{flex: 1, minWidth: 0}}>
                      <Text style={s.sheetRowText} numberOfLines={1}>{doc.title}</Text>
                      <Text style={s.docMeta}>{doc.pages.length} صفحة</Text>
                    </View>
                  </Pressable>
                );
              })}
            </ScrollView>
            <View style={{flexDirection: 'row', gap: 9, marginTop: 14}}>
              <Pressable style={[s.primaryBtn, {flex: 1, justifyContent: 'center', marginTop: 0}]}
                onPress={() => { setMergePicker(false); mergeSelected(); }}>
                <Icon name="merge" size={18} color="#fff" />
                <Text style={s.primaryBtnText}>دمج ({selectedIds.length})</Text>
              </Pressable>
              <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => setMergePicker(false)}>
                <Text style={{color: t.text, fontWeight: '800'}}>إلغاء</Text>
              </Pressable>
            </View>
          </View>
        </View>
      </Modal>

      <Modal visible={camCrop && !!camPages[camSel]} transparent animationType="slide" onRequestClose={() => setCamCrop(false)}>
        <View style={s.sheetBackdrop}>
          <View style={[s.sheet, {maxHeight: '94%'}]}>
            <View style={s.sheetHandle} />
            <Text style={s.sheetTitle}>تعديل القص</Text>
            <Text style={[s.infoText, {marginBottom: 12}]}>اسحب الزوايا الأربع على حواف المستند.</Text>
            {camPages[camSel] ? (
              <CornerEditor uri={'file://' + camPages[camSel].originalPath} corners={corners} setCorners={setCorners} color={t.primary} />
            ) : null}
            <View style={{flexDirection: 'row', gap: 9, marginTop: 14}}>
              <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={async () => {
                const p = camPages[camSel]; if (!p) return;
                try {
                  const r = await Native.detectCorners(p.originalPath || p.path);
                  const c = r?.corners;
                  if (Array.isArray(c) && c.length === 8) setCorners([[c[0],c[1]],[c[2],c[3]],[c[4],c[5]],[c[6],c[7]]]);
                } catch (e) {}
              }}>
                <Text style={{color: t.text, fontWeight: '800'}}>كشف تلقائي</Text>
              </Pressable>
              <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => setCorners([[0.01,0.01],[0.99,0.01],[0.99,0.99],[0.01,0.99]])}>
                <Text style={{color: t.text, fontWeight: '800'}}>إطار كامل</Text>
              </Pressable>
            </View>
            <View style={{flexDirection: 'row', gap: 9, marginTop: 9}}>
              <Pressable style={[s.primaryBtn, {flex: 1, justifyContent: 'center', marginTop: 0}]} onPress={async () => {
                const p = camPages[camSel]; if (!p) return;
                setCamBusy(true);
                try {
                  const flat = corners.flat();
                  const base: string = await Native.perspectiveCrop(p.originalPath, flat);
                  const updated = await applyReviewFilterTo({...p, basePath: base, corners: flat}, p.filter || 'original');
                  setCamPages(prev => prev.map((x, i) => i === camSel ? updated : x));
                  setCamCrop(false);
                } catch (e: any) { Alert.alert('تعذر القص', String(e?.message || e)); }
                finally { setCamBusy(false); }
              }}>
                <Icon name="check" size={18} color="#fff" /><Text style={s.primaryBtnText}>تطبيق القص</Text>
              </Pressable>
              <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => setCamCrop(false)}>
                <Text style={{color: t.text, fontWeight: '800'}}>إلغاء</Text>
              </Pressable>
            </View>
          </View>
        </View>
      </Modal>

      <Modal visible={scanSheet} transparent animationType="slide" onRequestClose={() => setScanSheet(false)}>
        <Pressable style={s.sheetBackdrop} onPress={() => setScanSheet(false)}>
          <Pressable style={[s.sheet, {maxHeight: '92%'}]} onPress={() => {}}>
            <View style={s.sheetHandle} />
            <Text style={s.sheetTitle}>نوع المسح</Text>
            <View style={{flexDirection: 'row', flexWrap: 'wrap', gap: 9}}>
              {[
                ['document', 'scan', 'مستند'], ['batch', 'layers', 'Batch متتابع'], ['id', 'id', 'بطاقة هوية'],
                ['passport', 'passport', 'جواز سفر'], ['book', 'book', 'كتاب'],
                ['qr', 'barcode', 'QR وباركود'],
              ].map(([key, icon, label]: any) => {
                const active = scanModeSel === key;
                return (
                  <Pressable key={key} onPress={() => setScanModeSel(key)} style={{
                    flexDirection: 'row', alignItems: 'center', gap: 7, paddingHorizontal: 15,
                    paddingVertical: 11, borderRadius: 999, borderWidth: active ? 2 : 1,
                    borderColor: active ? t.primary : t.line,
                    backgroundColor: active ? t.soft : t.card,
                  }}>
                    <Icon name={icon} size={18} color={active ? t.primaryDark : t.sub} />
                    <Text style={{color: active ? t.primaryDark : t.text, fontWeight: '800', fontSize: 13.5}}>{label}</Text>
                  </Pressable>
                );
              })}
            </View>
            <View style={[s.infoCard, {marginTop: 16, marginBottom: 0}]}>
              <Text style={s.infoText}>
                {scanModeSel === 'batch' ? 'امسح صفحة ورا صفحة باستمرار: بعد كل صفحة هيفتح الماسح لوحده للصفحة اللي بعدها من غير ما تضغط إضافة، وتقدر توقف مؤقتًا أو تنهي وتحفظ في أي وقت.'
                  : scanModeSel === 'id' ? 'سنرشدك خطوة بخطوة: صوّر وجه البطاقة أولًا ثم ظهرها، مع قص تلقائي بمقاس بطاقة ومعاينة قبل الحفظ وإعادة تصوير أي وجه.'
                  : scanModeSel === 'passport' ? 'افتح جواز السفر على صفحة البيانات وضعها مستوية بدون انعكاس ضوء، وسيُقص تلقائيًا بمقاس صفحة جواز 125×88 مم.'
                  : scanModeSel === 'book' ? 'افتح الكتاب على صفحتين متقابلتين وسيتم تقسيمهما تلقائيًا، الصفحة اليمنى أولًا.'
                  : scanModeSel === 'qr' ? 'وجّه الكاميرا نحو رمز QR أو الباركود وستتم قراءته فورًا.'
                  : 'ضع المستند على سطح مستوٍ وسيتعرف التطبيق على حوافه ويقصه ويصحح المنظور تلقائيًا، مع مسح متتابع لصفحات متعددة.'}
              </Text>
            </View>
            <Pressable style={[s.primaryBtn, {justifyContent: 'center'}]} onPress={() => {
              setScanSheet(false);
              if (scanModeSel === 'batch') startBatchScan();
              else if (scanModeSel === 'id') startIdFlow();
              else if (scanModeSel === 'qr') doBarcode();
              else doScanMode(scanModeSel);
            }}>
              <Icon name="scan" size={20} color="#fff" />
              <Text style={s.primaryBtnText}>ابدأ المسح</Text>
            </Pressable>
          </Pressable>
        </Pressable>
      </Modal>

      <Modal visible={!!batchFlow} transparent animationType="slide" onRequestClose={() => { batchStopRef.current = true; }}>
        <View style={s.sheetBackdrop}>
          <View style={[s.sheet, {maxHeight: '92%'}]}>
            <View style={s.sheetHandle} />
            <Text style={s.sheetTitle}>Batch Scan — {batchFlow?.paths.length || 0} صفحة</Text>
            <Text style={s.infoText}>
              {batchFlow?.paused
                ? 'متوقف مؤقتًا. راجع الصفحات أو احذف أي صفحة، ثم أكمل المسح أو أنهِ واحفظ.'
                : batchFlow?.paths.length
                  ? 'تم التقاط الصفحة. هيفتح الماسح لوحده للصفحة اللي بعدها…'
                  : 'وجّه الكاميرا نحو أول صفحة وسيبدأ المسح المتتابع.'}
            </Text>
            {batchFlow?.paths.length ? (
              <ScrollView horizontal showsHorizontalScrollIndicator={false} style={{marginTop: 14}}
                contentContainerStyle={{gap: 10, paddingBottom: 4}}>
                {batchFlow.paths.map((pth, i) => (
                  <View key={pth + i} style={{alignItems: 'center'}}>
                    <Image source={{uri: 'file://' + pth}}
                      style={{width: 74, height: 98, borderRadius: 12, backgroundColor: t.chip}} resizeMode="cover" />
                    <Text style={{color: t.sub, fontSize: 11, fontWeight: '800', marginTop: 4}}>{i + 1}</Text>
                    <Pressable onPress={() => {
                      batchPathsRef.current = batchPathsRef.current.filter((_, j) => j !== i);
                      setBatchFlow(f => f ? {...f, paths: [...batchPathsRef.current]} : f);
                    }} style={{marginTop: 2, paddingHorizontal: 10, paddingVertical: 3, borderRadius: 999, backgroundColor: t.soft}}>
                      <Text style={{color: '#c62828', fontSize: 11, fontWeight: '900'}}>حذف</Text>
                    </Pressable>
                  </View>
                ))}
              </ScrollView>
            ) : null}
            <View style={{flexDirection: 'row', gap: 10, marginTop: 16}}>
              <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => {
                const next = !batchPausedRef.current;
                batchPausedRef.current = next;
                setBatchFlow(f => f ? {...f, paused: next} : f);
              }}>
                <Text style={{color: t.primaryDark, fontWeight: '900'}}>
                  {batchFlow?.paused ? 'أكمل المسح' : 'إيقاف مؤقت'}
                </Text>
              </Pressable>
              <Pressable style={[s.primaryBtn, {flex: 1.4, justifyContent: 'center', marginTop: 0}]}
                onPress={() => { batchStopRef.current = true; batchPausedRef.current = false; }}>
                <Icon name="check" size={19} color="#fff" />
                <Text style={s.primaryBtnText}>إنهاء وحفظ ({batchFlow?.paths.length || 0})</Text>
              </Pressable>
            </View>
            <Text style={{color: t.sub, fontSize: 12, textAlign: 'center', marginTop: 10}}>
              أو اضغط رجوع داخل الماسح لإنهاء المسح وحفظ كل الصفحات
            </Text>
          </View>
        </View>
      </Modal>

      <Modal visible={!!idFlow} transparent animationType="slide" onRequestClose={() => setIdFlow(null)}>
        <View style={s.sheetBackdrop}>
          <View style={[s.sheet, {maxHeight: '92%'}]}>
            <View style={s.sheetHandle} />
            <Text style={s.sheetTitle}>مسح بطاقة هوية</Text>
            <View style={{flexDirection: 'row', gap: 8, marginBottom: 14}}>
              {[1, 2, 3].map(n => (
                <View key={n} style={{flex: 1, height: 5, borderRadius: 3,
                  backgroundColor: (idFlow?.step || 1) >= n ? t.primary : t.line}} />
              ))}
            </View>
            <ScrollView showsVerticalScrollIndicator={false}>
              {idFlow?.step === 1 && (<>
                <Text style={s.infoTitle}>الخطوة 1: وجه البطاقة</Text>
                <Text style={s.infoText}>ضع البطاقة على سطح داكن مستوٍ، وتجنب انعكاس الضوء على الصورة والبيانات. سيتم القص تلقائيًا بمقاس بطاقة.</Text>
                {idFlow.front ? (
                  <Image source={{uri: 'file://' + idFlow.front}} style={{width: '100%', height: 210, borderRadius: 18, marginTop: 14, backgroundColor: t.chip}} resizeMode="contain" />
                ) : null}
                <Pressable style={[s.primaryBtn, {justifyContent: 'center'}]} onPress={async () => {
                  const pth = await scanOneSide();
                  if (pth) setIdFlow(f => f ? {...f, front: pth} : f);
                }}>
                  <Icon name="camera" size={20} color="#fff" />
                  <Text style={s.primaryBtnText}>{idFlow.front ? 'إعادة تصوير الوجه' : 'تصوير وجه البطاقة'}</Text>
                </Pressable>
                {idFlow.front ? (
                  <Pressable style={[s.ghostBtn, {marginTop: 10}]} onPress={() => setIdFlow(f => f ? {...f, step: 2} : f)}>
                    <Text style={{color: t.primaryDark, fontWeight: '900'}}>التالي: ظهر البطاقة</Text>
                  </Pressable>
                ) : null}
              </>)}
              {idFlow?.step === 2 && (<>
                <Text style={s.infoTitle}>الخطوة 2: ظهر البطاقة</Text>
                <Text style={s.infoText}>اقلب البطاقة وصوّر الظهر بنفس الإضاءة، وسيتم القص تلقائيًا بمقاس بطاقة.</Text>
                {idFlow.back ? (
                  <Image source={{uri: 'file://' + idFlow.back}} style={{width: '100%', height: 210, borderRadius: 18, marginTop: 14, backgroundColor: t.chip}} resizeMode="contain" />
                ) : null}
                <Pressable style={[s.primaryBtn, {justifyContent: 'center'}]} onPress={async () => {
                  const pth = await scanOneSide();
                  if (pth) setIdFlow(f => f ? {...f, back: pth} : f);
                }}>
                  <Icon name="camera" size={20} color="#fff" />
                  <Text style={s.primaryBtnText}>{idFlow.back ? 'إعادة تصوير الظهر' : 'تصوير ظهر البطاقة'}</Text>
                </Pressable>
                <View style={{flexDirection: 'row', gap: 10, marginTop: 10}}>
                  <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => setIdFlow(f => f ? {...f, step: 1} : f)}>
                    <Text style={{color: t.text, fontWeight: '800'}}>رجوع للوجه</Text>
                  </Pressable>
                  <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => setIdFlow(f => f ? {...f, step: 3} : f)}>
                    <Text style={{color: t.primaryDark, fontWeight: '900'}}>{idFlow.back ? 'معاينة وحفظ' : 'تخطي الظهر'}</Text>
                  </Pressable>
                </View>
              </>)}
              {idFlow?.step === 3 && (<>
                <Text style={s.infoTitle}>معاينة قبل الحفظ</Text>
                <Text style={s.infoText}>سيتم ترتيب الوجهين في صفحة واحدة أنيقة بمقاس A4.</Text>
                {idFlow.front ? (
                  <Image source={{uri: 'file://' + idFlow.front}} style={{width: '100%', height: 190, borderRadius: 18, marginTop: 14, backgroundColor: t.chip}} resizeMode="contain" />
                ) : null}
                {idFlow.back ? (
                  <Image source={{uri: 'file://' + idFlow.back}} style={{width: '100%', height: 190, borderRadius: 18, marginTop: 12, backgroundColor: t.chip}} resizeMode="contain" />
                ) : null}
                <Pressable style={[s.primaryBtn, {justifyContent: 'center'}]} onPress={saveIdFlow}>
                  <Icon name="check" size={20} color="#fff" />
                  <Text style={s.primaryBtnText}>حفظ كمستند</Text>
                </Pressable>
                <View style={{flexDirection: 'row', gap: 10, marginTop: 10}}>
                  <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => setIdFlow(f => f ? {...f, step: 1} : f)}>
                    <Text style={{color: t.text, fontWeight: '800'}}>إعادة الوجه</Text>
                  </Pressable>
                  <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => setIdFlow(f => f ? {...f, step: 2} : f)}>
                    <Text style={{color: t.text, fontWeight: '800'}}>إعادة الظهر</Text>
                  </Pressable>
                </View>
              </>)}
              <Pressable style={{alignItems: 'center', paddingVertical: 14}} onPress={() => setIdFlow(null)}>
                <Text style={{color: t.danger, fontWeight: '800'}}>إلغاء</Text>
              </Pressable>
            </ScrollView>
          </View>
        </View>
      </Modal>


      <Modal visible={updatePhase !== null} transparent animationType="fade"
        onRequestClose={() => { if (updatePhase !== 'downloading') setUpdatePhase(null); }}>
        <View style={s.modalBackdrop}>
          <View style={[s.modalCard, {maxHeight: '88%'}]}>
            <View style={{flexDirection: 'row', alignItems: 'center', gap: 13}}>
              <View style={{width: 54, height: 54, borderRadius: 18, overflow: 'hidden', alignItems: 'center', justifyContent: 'center'}}>
                <GradientBg from={t.primary} to={t.header} />
                <Icon name="download" size={27} color="#fff" sw={2.1} />
              </View>
              <View style={{flex: 1}}>
                <Text style={s.modalTitle}>
                  {updatePhase === 'checking' ? 'جارٍ التحقق من التحديثات'
                    : updatePhase === 'downloading' ? 'جارٍ تنزيل التحديث'
                    : updatePhase === 'installing' ? 'اكتمل التنزيل'
                    : updatePhase === 'uptodate' ? 'أنت على أحدث إصدار'
                    : updatePhase === 'error' ? 'حدثت مشكلة'
                    : 'يوجد تحديث جديد'}
                </Text>
                <Text style={s.infoText}>
                  {updateInfo && updatePhase !== 'uptodate'
                    ? `الإصدار ${updateInfo.version}  •  الحالي ${APP_VERSION}`
                    : `إصدارك الحالي ${APP_VERSION}`}
                </Text>
              </View>
            </View>

            {updatePhase === 'checking' ? (
              <View style={{alignItems: 'center', paddingVertical: 30, gap: 14}}>
                <ActivityIndicator size="large" color={t.primary} />
                <Text style={s.infoText}>نتحقق من أحدث إصدار على GitHub…</Text>
              </View>
            ) : null}

            {updatePhase === 'uptodate' ? (
              <View style={{alignItems: 'center', paddingVertical: 24, gap: 10}}>
                <Icon name="check" size={44} color={t.primary} sw={2.4} />
                <Text style={s.infoText}>لا يوجد إصدار أحدث حاليًا.</Text>
              </View>
            ) : null}

            {(updatePhase === 'available' || updatePhase === 'error') && updateInfo ? (
              <ScrollView style={{marginTop: 14}} showsVerticalScrollIndicator={false}>
                <View style={{flexDirection: 'row', gap: 9}}>
                  <View style={{flex: 1, backgroundColor: t.chip, borderRadius: 16, padding: 12, alignItems: 'center'}}>
                    <Text style={{color: t.sub, fontSize: 11.5, fontWeight: '700'}}>حجم التحميل</Text>
                    <Text style={{color: t.text, fontSize: 15, fontWeight: '900', marginTop: 3}}>{fmtMB(updateInfo.size)}</Text>
                  </View>
                  <View style={{flex: 1, backgroundColor: t.chip, borderRadius: 16, padding: 12, alignItems: 'center'}}>
                    <Text style={{color: t.sub, fontSize: 11.5, fontWeight: '700'}}>تاريخ الإصدار</Text>
                    <Text style={{color: t.text, fontSize: 13.5, fontWeight: '900', marginTop: 3}}>{updateInfo.date || '—'}</Text>
                  </View>
                </View>
                {updateInfo.notes ? (
                  <View style={{marginTop: 14}}>
                    <Text style={[s.infoTitle, {fontSize: 14}]}>ما الجديد؟</Text>
                    <Text style={[s.infoText, {lineHeight: 22}]}>{updateInfo.notes}</Text>
                  </View>
                ) : null}
                {updatePhase === 'error' && updateError ? (
                  <Text style={{color: t.danger, fontSize: 13.5, lineHeight: 21, marginTop: 12, textAlign: 'right', fontWeight: '700'}}>{updateError}</Text>
                ) : null}
              </ScrollView>
            ) : null}

            {updatePhase === 'error' && !updateInfo ? (
              <Text style={{color: t.danger, fontSize: 13.5, lineHeight: 21, marginTop: 14, textAlign: 'right', fontWeight: '700'}}>{updateError}</Text>
            ) : null}

            {updatePhase === 'downloading' || updatePhase === 'installing' ? (
              <View style={{marginTop: 18}}>
                <View style={{flexDirection: 'row', alignItems: 'flex-end', justifyContent: 'space-between'}}>
                  <Text style={{color: t.primaryDark, fontSize: 30, fontWeight: '900'}}>
                    {updatePhase === 'installing' ? '100%' : Math.floor(updateProgress.percent) + '%'}
                  </Text>
                  <Text style={{color: t.sub, fontSize: 13, fontWeight: '800'}}>
                    {fmtMB(updateProgress.downloaded)} / {fmtMB(updateProgress.total || updateInfo?.size || 0)}
                  </Text>
                </View>
                <View style={{height: 13, borderRadius: 999, backgroundColor: t.chip, overflow: 'hidden', marginTop: 9, direction: 'ltr'}}>
                  <View style={{height: '100%', borderRadius: 999, backgroundColor: t.primary,
                    width: ((updatePhase === 'installing' ? 100 : updateProgress.percent) + '%') as any}} />
                </View>
                <View style={{flexDirection: 'row', gap: 9, marginTop: 13}}>
                  <View style={{flex: 1, backgroundColor: t.chip, borderRadius: 16, padding: 11, alignItems: 'center'}}>
                    <Text style={{color: t.sub, fontSize: 11.5, fontWeight: '700'}}>سرعة التحميل</Text>
                    <Text style={{color: t.text, fontSize: 14.5, fontWeight: '900', marginTop: 2}}>
                      {updatePhase === 'installing' ? '—' : fmtSpeed(updateProgress.speedBps)}
                    </Text>
                  </View>
                  <View style={{flex: 1, backgroundColor: t.chip, borderRadius: 16, padding: 11, alignItems: 'center'}}>
                    <Text style={{color: t.sub, fontSize: 11.5, fontWeight: '700'}}>الوقت المتبقي</Text>
                    <Text style={{color: t.text, fontSize: 14.5, fontWeight: '900', marginTop: 2}}>
                      {updatePhase === 'installing' ? 'جارٍ فتح المثبت…' : fmtEta(updateProgress.etaSec)}
                    </Text>
                  </View>
                </View>
                <Text style={[s.infoText, {textAlign: 'center', marginTop: 12}]}>
                  {updatePhase === 'installing' ? 'اكتمل التنزيل، جارٍ فتح المثبت…' : 'لا تغلق التطبيق أثناء التنزيل.'}
                </Text>
              </View>
            ) : null}

            <View style={{flexDirection: 'row', gap: 10, marginTop: 18}}>
              {updatePhase === 'available' && updateInfo ? (<>
                <Pressable style={[s.primaryBtn, {flex: 1, justifyContent: 'center', marginTop: 0}]}
                  onPress={() => startUpdateDownload(updateInfo)}>
                  <Icon name="download" size={18} color="#fff" />
                  <Text style={s.primaryBtnText}>تحديث الآن</Text>
                </Pressable>
                <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => setUpdatePhase(null)}>
                  <Text style={{color: t.text, fontWeight: '800', fontSize: 15}}>لاحقًا</Text>
                </Pressable>
              </>) : null}
              {updatePhase === 'downloading' ? (
                <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => { Native.cancelUpdateDownload?.().catch(() => {}); }}>
                  <Text style={{color: t.danger, fontWeight: '900', fontSize: 15}}>إلغاء التحميل</Text>
                </Pressable>
              ) : null}
              {updatePhase === 'error' ? (<>
                <Pressable style={[s.primaryBtn, {flex: 1, justifyContent: 'center', marginTop: 0}]}
                  onPress={() => updateInfo ? startUpdateDownload(updateInfo) : checkForUpdates(true)}>
                  <Text style={s.primaryBtnText}>إعادة المحاولة</Text>
                </Pressable>
                <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => setUpdatePhase(null)}>
                  <Text style={{color: t.text, fontWeight: '800', fontSize: 15}}>إغلاق</Text>
                </Pressable>
              </>) : null}
              {updatePhase === 'uptodate' ? (
                <Pressable style={[s.primaryBtn, {flex: 1, justifyContent: 'center', marginTop: 0}]} onPress={() => setUpdatePhase(null)}>
                  <Text style={s.primaryBtnText}>تمام</Text>
                </Pressable>
              ) : null}
              {updatePhase === 'checking' ? (
                <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => setUpdatePhase(null)}>
                  <Text style={{color: t.text, fontWeight: '800', fontSize: 15}}>إلغاء</Text>
                </Pressable>
              ) : null}
            </View>
          </View>
        </View>
      </Modal>

      {busy ? (
        <View style={s.busyOverlay}>
          <View style={s.busyCard}>
            <ActivityIndicator size="large" color={t.primary} />
            <Text style={s.busyText}>{busy}</Text>
          </View>
        </View>
      ) : null}

      {toast ? (
        <View style={s.toast}><Text style={s.toastText}>{toast}</Text></View>
      ) : null}

      <Modal visible={!!sheetDoc} transparent animationType="slide" onRequestClose={() => setSheetDoc(null)}>
        <Pressable style={s.sheetBackdrop} onPress={() => setSheetDoc(null)}>
          <Pressable style={[s.sheet, {maxHeight: '88%'}]} onPress={() => {}}>
            <View style={s.sheetHandle} />
            <Text style={s.sheetTitle} numberOfLines={1}>{sheetDoc?.title}</Text>
            {sheetDoc && (<>
              <Pressable style={s.sheetRow} onPress={() => { const d = sheetDoc; setSheetDoc(null); setShareQuality(pdfQuality); setShareDoc(d); }}>
                <Icon name="share" size={21} color={t.primaryDark} /><Text style={s.sheetRowText}>مشاركة: PDF وWord وصورة طويلة وصور</Text>
              </Pressable>
              <Pressable style={s.sheetRow} onPress={() => { const d = sheetDoc; setSheetDoc(null); setExportPageSize(defaultPageSize); setExportQuality(pdfQuality); setExportDoc(d); }}>
                <Icon name="download" size={21} color={t.primaryDark} /><Text style={s.sheetRowText}>مركز التصدير: PDF وWord وصور وZIP</Text>
              </Pressable>
              <Pressable style={s.sheetRow} onPress={() => {
                setSelectedIds(prev => prev.includes(sheetDoc.id) ? prev.filter(id => id !== sheetDoc.id) : [...prev, sheetDoc.id]);
                setSheetDoc(null); showToast('اضغط مطولًا على مستندات أخرى ثم دمج');
              }}>
                <Icon name="checkSquare" size={21} color={t.primaryDark} /><Text style={s.sheetRowText}>تحديد للدمج</Text>
              </Pressable>
              <Pressable style={s.sheetRow} onPress={() => { const d = sheetDoc; setSheetDoc(null); duplicateDoc(d); }}>
                <Icon name="copy" size={21} color={t.primaryDark} /><Text style={s.sheetRowText}>نسخ المستند</Text>
              </Pressable>
              <Pressable style={s.sheetRow} onPress={() => { setRenameDoc(sheetDoc); setRenameText(sheetDoc.title); setSheetDoc(null); }}>
                <Icon name="edit" size={21} color={t.primaryDark} /><Text style={s.sheetRowText}>إعادة تسمية</Text>
              </Pressable>
              <Pressable style={s.sheetRow} onPress={() => { updateDoc(sheetDoc.id, {favorite: !sheetDoc.favorite}); setSheetDoc(null); }}>
                <Icon name="star" size={21} color="#FFB020" /><Text style={s.sheetRowText}>{sheetDoc.favorite ? 'إزالة من المفضلة' : 'إضافة للمفضلة'}</Text>
              </Pressable>
              <Pressable style={s.sheetRow} onPress={() => deleteDoc(sheetDoc)}>
                <Icon name="trash" size={21} color={t.danger} /><Text style={[s.sheetRowText, {color: t.danger}]}>حذف المستند</Text>
              </Pressable>
            </>)}
          </Pressable>
        </Pressable>
      </Modal>

      <Modal visible={!!renameDoc} transparent animationType="fade" onRequestClose={() => setRenameDoc(null)}>
        <View style={s.modalBackdrop}>
          <View style={s.modalCard}>
            <Text style={s.modalTitle}>إعادة تسمية المستند</Text>
            <TextInput value={renameText} onChangeText={setRenameText} style={s.modalInput} autoFocus />
            <View style={{flexDirection: 'row', gap: 10, marginTop: 16}}>
              <Pressable style={[s.primaryBtn, {flex: 1, justifyContent: 'center'}]} onPress={() => {
                if (renameDoc && renameText.trim()) updateDoc(renameDoc.id, {title: renameText.trim()});
                setRenameDoc(null); showToast('تم تغيير الاسم');
              }}>
                <Icon name="check" size={19} color="#fff" /><Text style={s.primaryBtnText}>حفظ</Text>
              </Pressable>
              <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => setRenameDoc(null)}>
                <Text style={{color: t.text, fontWeight: '700'}}>إلغاء</Text>
              </Pressable>
            </View>
          </View>
        </View>
      </Modal>

      <Modal visible={ocrText !== null} transparent animationType="slide" onRequestClose={() => setOcrText(null)}>
        <View style={s.modalBackdrop}>
          <View style={[s.modalCard, {maxHeight: '78%'}]}>
            <View style={{flexDirection: 'row', alignItems: 'center'}}>
              <Text style={[s.modalTitle, {flex: 1}]}>النص المستخرج</Text>
              <Pressable onPress={() => setOcrText(null)}><Icon name="x" size={21} color={t.sub} /></Pressable>
            </View>
            <ScrollView style={{marginTop: 10}}>
              <Text selectable style={s.ocrText}>{ocrText}</Text>
            </ScrollView>
            <Pressable style={[s.primaryBtn, {justifyContent: 'center', marginTop: 14}]} onPress={async () => {
              await Native.setClipboard(ocrText || '').catch(() => {});
              showToast('نُسخ النص');
            }}>
              <Icon name="copy" size={19} color="#fff" /><Text style={s.primaryBtnText}>نسخ النص</Text>
            </Pressable>
          </View>
        </View>
      </Modal>

      <Modal visible={visionSheetPath !== null} transparent animationType="slide"
        onRequestClose={() => { if (!visionRunning) setVisionSheetPath(null); }}>
        <View style={s.modalBackdrop}>
          <View style={[s.modalCard, {maxHeight: '86%'}]}>
            <View style={{flexDirection: 'row', alignItems: 'center'}}>
              <Text style={[s.modalTitle, {flex: 1}]}>فهم بصري ذكي</Text>
              <Pressable onPress={() => { if (!visionRunning) setVisionSheetPath(null); }}>
                <Icon name="x" size={21} color={t.sub} />
              </Pressable>
            </View>
            <Text style={s.infoText}>
              LFM2.5-VL-450M على جهازك أوفلاين بالكامل. راجع الأرقام المهمة ضد OCR أو الأصل.
            </Text>
            <View style={{flexDirection: 'row', flexWrap: 'wrap', gap: 8, marginTop: 12}}>
              {VISION_TASKS.map(task => (
                <Chip key={task.key} label={task.label} active={visionTask === task.key}
                  onPress={() => setVisionTask(task.key)} />
              ))}
              <Chip label="سؤال حر" active={visionTask === 'ask'} onPress={() => setVisionTask('ask')} />
            </View>
            {visionTask === 'ask' ? (
              <TextInput value={visionQuestion} onChangeText={setVisionQuestion}
                placeholder="اسأل عن الصفحة… مثال: ما تاريخ هذا المستند؟"
                placeholderTextColor={t.sub} style={[s.modalInput, {marginTop: 12}]} />
            ) : null}
            <ScrollView style={{marginTop: 12, minHeight: 90}}>
              {visionRunning && !visionResult ? (
                <View style={{flexDirection: 'row', alignItems: 'center', gap: 10, paddingVertical: 14}}>
                  <ActivityIndicator color={t.primary} />
                  <Text style={s.infoText}>النموذج بيقرأ الصفحة على الجهاز… أول مرة ممكن تاخد وقت أطول.</Text>
                </View>
              ) : null}
              {visionResult ? <Text selectable style={s.ocrText}>{visionResult}</Text> : null}
            </ScrollView>
            <View style={{flexDirection: 'row', gap: 10, marginTop: 14}}>
              {visionRunning ? (
                <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => stopVision()}>
                  <Text style={{color: t.danger, fontWeight: '800'}}>إيقاف</Text>
                </Pressable>
              ) : (
                <Pressable style={[s.primaryBtn, {flex: 1, justifyContent: 'center', marginTop: 0}]}
                  onPress={runVision}>
                  <Icon name="eye" size={18} color="#fff" />
                  <Text style={s.primaryBtnText}>تشغيل</Text>
                </Pressable>
              )}
              {visionResult && !visionRunning ? (
                <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={async () => {
                  await Native.setClipboard(visionResult).catch(() => {});
                  showToast('نُسخت النتيجة');
                }}>
                  <Text style={{color: t.text, fontWeight: '800'}}>نسخ النتيجة</Text>
                </Pressable>
              ) : null}
            </View>
          </View>
        </View>
      </Modal>

      <Modal visible={locked} transparent={false} animationType="fade">
        <View style={{flex: 1, backgroundColor: t.header, alignItems: 'center', justifyContent: 'center', padding: 28, direction: 'rtl'}}>
          <View style={{width: 92, height: 92, borderRadius: 28, backgroundColor: 'rgba(255,255,255,0.13)', alignItems: 'center', justifyContent: 'center'}}>
            <Icon name="lock" size={46} color="#fff" />
          </View>
          <Text style={{color: '#fff', fontSize: 25, fontWeight: '900', marginTop: 20}}>Advanced Cam Scan</Text>
          <Text style={{color: '#A9D8CE', marginTop: 7}}>أدخل الرقم السري لفتح مستنداتك</Text>
          <TextInput value={pinInput} onChangeText={setPinInput} keyboardType="number-pad"
            secureTextEntry placeholder="••••" placeholderTextColor="#7FA79D"
            style={{width: '100%', height: 58, borderRadius: 17, backgroundColor: '#fff', textAlign: 'center', fontSize: 22, marginTop: 26, color: '#12211D'}} />
          <Pressable style={[s.primaryBtn, {width: '100%', justifyContent: 'center'}]} onPress={async () => {
            const hash = await Native.hashText(pinInput);
            if (hash === pinHash) { setLocked(false); setPinInput(''); }
            else { Alert.alert('رقم سري غير صحيح'); }
          }}>
            <Icon name="check" size={20} color="#fff" /><Text style={s.primaryBtnText}>فتح التطبيق</Text>
          </Pressable>
        </View>
      </Modal>

      <Modal visible={!!exportDoc} transparent animationType="slide" onRequestClose={() => setExportDoc(null)}>
        <View style={s.sheetBackdrop}>
          <View style={[s.sheet, {maxHeight: '88%'}]}>
            <View style={s.sheetHandle} />
            <Text style={s.sheetTitle}>مركز التصدير</Text>
            <ScrollView showsVerticalScrollIndicator={false}>
              <Text style={s.infoText}>الصيغة</Text>
              <View style={{flexDirection: 'row', flexWrap: 'wrap', gap: 8, marginTop: 9}}>
                {[['pdf', 'PDF'], ['docx', 'Word DOCX'], ['xlsx', 'Excel جدول'], ['txt', 'TXT'], ['jpg', 'JPG'], ['png', 'PNG'], ['webp', 'WEBP'], ['zip', 'ZIP شامل']].map(([key, label]) => (
                  <Chip key={key} label={label} active={exportFormat === key} onPress={() => setExportFormat(key)} />
                ))}
              </View>
              {(exportFormat === 'pdf' || exportFormat === 'zip') && (<>
                <Text style={[s.infoText, {marginTop: 16}]}>مقاس الصفحة</Text>
                <View style={{flexDirection: 'row', flexWrap: 'wrap', gap: 8, marginTop: 9}}>
                  {['A4', 'A5', 'A3', 'LETTER', 'LEGAL'].map(size => (
                    <Chip key={size} label={size} active={exportPageSize === size} onPress={() => setExportPageSize(size)} />
                  ))}
                </View>
                <Text style={[s.infoText, {marginTop: 16}]}>الاتجاه</Text>
                <View style={{flexDirection: 'row', flexWrap: 'wrap', gap: 8, marginTop: 9}}>
                  {[['auto', 'تلقائي'], ['portrait', 'عمودي'], ['landscape', 'أفقي']].map(([key, label]) => (
                    <Chip key={key} label={label} active={exportOrientation === key} onPress={() => setExportOrientation(key)} />
                  ))}
                </View>
              </>)}
              <Text style={[s.infoText, {marginTop: 16}]}>الجودة والضغط</Text>
              <View style={{flexDirection: 'row', flexWrap: 'wrap', gap: 8, marginTop: 9}}>
                {[['high', 'عالية'], ['medium', 'متوسطة'], ['small', 'مضغوطة']].map(([key, label]) => (
                  <Chip key={key} label={label} active={exportQuality === key} onPress={() => setExportQuality(key)} />
                ))}
              </View>
              {(exportFormat === 'docx' || exportFormat === 'zip') && (
                <Pressable style={[s.settingRow, {marginTop: 16}]} onPress={() => setDocxImages(v => !v)}>
                  <View style={[s.toolIcon, {backgroundColor: t.soft}]}><Icon name="image" size={21} color={t.primaryDark} /></View>
                  <View style={{flex: 1}}>
                    <Text style={s.folderName}>تضمين صور الصفحات في Word</Text>
                    <Text style={s.docMeta}>نص OCR منظم ثم صور الصفحات داخل DOCX</Text>
                  </View>
                  <View style={[s.switchTrack, docxImages && {backgroundColor: t.primary}]}>
                    <View style={[s.switchThumb, docxImages && {transform: [{translateX: 20}]}]} />
                  </View>
                </Pressable>
              )}
              {(exportFormat === 'docx' || exportFormat === 'txt' || exportFormat === 'xlsx' || exportFormat === 'zip') && (<>
                <Text style={[s.infoText, {marginTop: 16}]}>لغة استخراج النص OCR</Text>
                <View style={{flexDirection: 'row', flexWrap: 'wrap', gap: 8, marginTop: 9}}>
                  {OCR_LANGS.map(l => (
                    <Chip key={l.key} label={l.label} active={ocrLang === l.key} onPress={() => setOcrLang(l.key)} />
                  ))}
                </View>
              </>)}
              {(exportFormat === 'pdf' || exportFormat === 'zip') && (<>
                <Pressable style={[s.settingRow, {marginTop: 16}]} onPress={() => setExportSearchable(v => !v)}>
                  <View style={[s.toolIcon, {backgroundColor: t.soft}]}><Icon name="search" size={21} color={t.primaryDark} /></View>
                  <View style={{flex: 1}}>
                    <Text style={s.folderName}>PDF قابل للبحث</Text>
                    <Text style={s.docMeta}>طبقة نص عربية وإنجليزية غير مرئية فوق الصورة — بحث ونسخ من أي قارئ</Text>
                  </View>
                  <View style={[s.switchTrack, exportSearchable && {backgroundColor: t.primary}]}>
                    <View style={[s.switchThumb, exportSearchable && {transform: [{translateX: 20}]}]} />
                  </View>
                </Pressable>
                <Text style={[s.infoText, {marginTop: 16}]}>قفل PDF بكلمة مرور (اختياري)</Text>
                <TextInput value={exportPassword} onChangeText={setExportPassword}
                  secureTextEntry placeholder="كلمة المرور — اتركها فارغة بدون قفل"
                  placeholderTextColor={t.sub} style={s.modalInput} />
                {exportPassword ? (
                  <TextInput value={exportPassword2} onChangeText={setExportPassword2}
                    secureTextEntry placeholder="تأكيد كلمة المرور"
                    placeholderTextColor={t.sub} style={s.modalInput} />
                ) : null}
                <Text style={[s.infoText, {marginTop: 8}]}>
                  تشفير AES-128 حقيقي: الملف مش هيفتح في أي قارئ خارجي غير بكلمة المرور دي. احفظها، مفيش استرجاع.
                </Text>
              </>)}
              <Text style={[s.infoText, {marginTop: 12}]}>
                Word وTXT يستخرجان النص على الجهاز بنموذج PP-OCRv5 الذكي عربي وإنجليزي، بدون إنترنت.
                النص المصحح من «تصحيح OCR» هو المستخدم في كل الصيغ.
              </Text>
            </ScrollView>
            <View style={{flexDirection: 'row', gap: 9, marginTop: 16}}>
              <Pressable style={[s.primaryBtn, {flex: 1, justifyContent: 'center', marginTop: 0}]} onPress={() => performExport('share')}>
                <Icon name="share" size={18} color="#fff" /><Text style={s.primaryBtnText}>مشاركة</Text>
              </Pressable>
              <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => performExport('save')}>
                <Text style={{color: t.text, fontWeight: '900'}}>حفظ</Text>
              </Pressable>
              <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => performExport('print')}>
                <Text style={{color: t.text, fontWeight: '900'}}>طباعة</Text>
              </Pressable>
            </View>
            <Pressable style={[s.ghostBtn, {marginTop: 9}]} onPress={() => setExportDoc(null)}>
              <Text style={{color: t.text, fontWeight: '800'}}>إلغاء</Text>
            </Pressable>
          </View>
        </View>
      </Modal>


      <Modal visible={!!eraser} transparent animationType="slide" onRequestClose={() => setEraser(null)}>
        <View style={s.sheetBackdrop}>
          <View style={[s.sheet, {maxHeight: '92%'}]}>
            <View style={s.sheetHandle} />
            <Text style={s.sheetTitle}>محو ذكي</Text>
            <Text style={s.infoText}>اسحب بإصبعك مستطيلًا فوق العنصر اللي عايز تمحيه (ختم، توقيع، ظل، كتابة). المحو بيرمم الخلفية، والنص اللي تحت المستطيل مش هيتسترجع. الأصل محفوظ وتقدر تتراجع.</Text>
            <View
              onLayout={e => setEraseBox({w: e.nativeEvent.layout.width, h: e.nativeEvent.layout.height})}
              onTouchStart={e => {
                const {locationX, locationY} = e.nativeEvent;
                setEraseRect([locationX / eraseBox.w, locationY / eraseBox.h, locationX / eraseBox.w, locationY / eraseBox.h]);
              }}
              onTouchMove={e => {
                const {locationX, locationY} = e.nativeEvent;
                setEraseRect(prev => prev ? [prev[0], prev[1],
                  Math.min(1, Math.max(0, locationX / eraseBox.w)),
                  Math.min(1, Math.max(0, locationY / eraseBox.h))] : prev);
              }}
              style={{width: '100%', aspectRatio: eraseAspect, maxHeight: 520, marginTop: 12,
                borderRadius: 14, overflow: 'hidden', backgroundColor: '#111'}}>
              {eraser ? (
                <Image source={{uri: 'file://' + eraser.path}} style={{width: '100%', height: '100%'}}
                  resizeMode="stretch"
                  onLoad={e => { const src: any = e.nativeEvent.source; if (src?.width && src?.height) setEraseAspect(src.width / src.height); }} />
              ) : null}
              {eraseRect ? (
                <View pointerEvents="none" style={{position: 'absolute',
                  left: Math.min(eraseRect[0], eraseRect[2]) * eraseBox.w,
                  top: Math.min(eraseRect[1], eraseRect[3]) * eraseBox.h,
                  width: Math.abs(eraseRect[2] - eraseRect[0]) * eraseBox.w,
                  height: Math.abs(eraseRect[3] - eraseRect[1]) * eraseBox.h,
                  borderWidth: 2, borderColor: '#ff5252', backgroundColor: 'rgba(255,82,82,0.25)'}} />
              ) : null}
            </View>
            <View style={{flexDirection: 'row', gap: 9, marginTop: 16}}>
              <Pressable style={[s.primaryBtn, {flex: 1, justifyContent: 'center', marginTop: 0}]} onPress={async () => {
                if (!eraser || !eraseRect) { showToast('اسحب مستطيلًا فوق العنصر الأول'); return; }
                const rect = [Math.min(eraseRect[0], eraseRect[2]), Math.min(eraseRect[1], eraseRect[3]),
                  Math.max(eraseRect[0], eraseRect[2]), Math.max(eraseRect[1], eraseRect[3])];
                if (rect[2] - rect[0] < 0.01 || rect[3] - rect[1] < 0.01) { showToast('المستطيل صغير قوي'); return; }
                const target = eraser;
                setEraser(null); setBusy('جارٍ المحو الذكي…');
                try {
                  const out: string = await Native.magicEraseRects(target.path, [rect]);
                  target.onDone(out);
                } catch (e: any) { Alert.alert('تعذر المحو', String(e?.message || e)); }
                finally { setBusy(''); }
              }}>
                <Icon name="wand" size={18} color="#fff" /><Text style={s.primaryBtnText}>امحِ المنطقة</Text>
              </Pressable>
              <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => setEraser(null)}>
                <Text style={{color: t.text, fontWeight: '800'}}>إلغاء</Text>
              </Pressable>
            </View>
          </View>
        </View>
      </Modal>

      <Modal visible={!!barcodeResult} transparent animationType="slide" onRequestClose={() => setBarcodeResult(null)}>
        <View style={s.modalBackdrop}>
          <View style={s.modalCard}>
            <Text style={s.modalTitle}>نتيجة QR / باركود</Text>
            <Text selectable style={[s.ocrText, {marginTop: 14}]}>{barcodeResult?.displayValue || barcodeResult?.rawValue}</Text>
            <View style={{flexDirection: 'row', gap: 9, marginTop: 18}}>
              <Pressable style={[s.primaryBtn, {flex: 1, justifyContent: 'center', marginTop: 0}]} onPress={async () => {
                await Native.setClipboard(barcodeResult?.rawValue || '');
                showToast('نُسخت النتيجة');
              }}>
                <Icon name="copy" size={18} color="#fff" /><Text style={s.primaryBtnText}>نسخ</Text>
              </Pressable>
              <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => setBarcodeResult(null)}>
                <Text style={{color: t.text, fontWeight: '800'}}>إغلاق</Text>
              </Pressable>
            </View>
          </View>
        </View>
      </Modal>

      <Modal visible={showAdjust && !!current} transparent animationType="slide" onRequestClose={() => setShowAdjust(false)}>
        <View style={s.sheetBackdrop}>
          <View style={[s.sheet, {maxHeight: '92%'}]}>
            <View style={s.sheetHandle} />
            <Text style={s.sheetTitle}>ضبط احترافي للصورة</Text>
            <ScrollView showsVerticalScrollIndicator={false}>
            <Slider label="السطوع" value={adjust.brightness} min={-100} max={100} color={t.primary} textColor={t.text} subColor={t.sub}
              onChange={(v: number) => setAdjust(prev => ({...prev, brightness: v}))} />
            <Slider label="التباين" value={adjust.contrast} min={-100} max={100} color={t.primary} textColor={t.text} subColor={t.sub}
              onChange={(v: number) => setAdjust(prev => ({...prev, contrast: v}))} />
            <Slider label="التشبع" value={adjust.saturation} min={-100} max={100} color={t.primary} textColor={t.text} subColor={t.sub}
              onChange={(v: number) => setAdjust(prev => ({...prev, saturation: v}))} />
            <Slider label="الحدة" value={adjust.sharpness} min={0} max={100} color={t.primary} textColor={t.text} subColor={t.sub}
              onChange={(v: number) => setAdjust(prev => ({...prev, sharpness: v}))} />
            <Slider label="حرارة اللون" value={adjust.temperature} min={-100} max={100} color={t.primary} textColor={t.text} subColor={t.sub}
              onChange={(v: number) => setAdjust(prev => ({...prev, temperature: v}))} />
            </ScrollView>
            <View style={{flexDirection: 'row', gap: 9, marginTop: 8}}>
              <Pressable style={[s.primaryBtn, {flex: 1, justifyContent: 'center', marginTop: 0}]} onPress={async () => {
                if (!current) return;
                setBusy('جارٍ تطبيق الضبط…');
                try {
                  const out: string = await Native.adjustImage(
                    current.pages[pageIdx], adjust.brightness, adjust.contrast,
                    adjust.saturation, adjust.sharpness, adjust.temperature);
                  await replacePage(current, pageIdx, out);
                  setShowAdjust(false); showToast('تم تطبيق الضبط الاحترافي');
                } catch (e: any) { Alert.alert('تعذر الضبط', String(e?.message || e)); }
                finally { setBusy(''); }
              }}>
                <Icon name="check" size={18} color="#fff" /><Text style={s.primaryBtnText}>تطبيق</Text>
              </Pressable>
              <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => setShowAdjust(false)}>
                <Text style={{color: t.text, fontWeight: '800'}}>إلغاء</Text>
              </Pressable>
            </View>
          </View>
        </View>
      </Modal>

      <Modal visible={showCrop && !!current} transparent animationType="slide" onRequestClose={() => setShowCrop(false)}>
        <View style={s.sheetBackdrop}>
          <View style={[s.sheet, {maxHeight: '94%'}]}>
            <View style={s.sheetHandle} />
            <Text style={s.sheetTitle}>تعديل القص</Text>
            <Text style={[s.infoText, {marginBottom: 12}]}>اسحب الزوايا الأربع على حواف المستند — يظهر مكبر أثناء السحب، وفيه هامش أمان حتى لا يُقص محتوى.</Text>
            {current ? (
              <CornerEditor uri={'file://' + cropSourcePath(current, pageIdx)} corners={corners} setCorners={setCorners} color={t.primary} />
            ) : null}
            <View style={{flexDirection: 'row', gap: 9, marginTop: 14}}>
              <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={async () => {
                try {
                  const r = await Native.detectCorners(cropSourcePath(current, pageIdx));
                  const c = r?.corners;
                  if (Array.isArray(c) && c.length === 8) setCorners([[c[0],c[1]],[c[2],c[3]],[c[4],c[5]],[c[6],c[7]]]);
                } catch (e) {}
              }}>
                <Text style={{color: t.text, fontWeight: '800'}}>كشف تلقائي</Text>
              </Pressable>
              <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => setCorners([[0.01,0.01],[0.99,0.01],[0.99,0.99],[0.01,0.99]])}>
                <Text style={{color: t.text, fontWeight: '800'}}>إطار كامل</Text>
              </Pressable>
            </View>
            <View style={{flexDirection: 'row', gap: 9, marginTop: 9}}>
              <Pressable style={[s.primaryBtn, {flex: 1, justifyContent: 'center', marginTop: 0}]} onPress={async () => {
                if (!current) return;
                setBusy('جارٍ القص بتصحيح المنظور…');
                try {
                  const flat = corners.flat();
                  const meta = current.pageMeta?.[pageIdx];
                  const src = cropSourcePath(current, pageIdx);
                  let out: string = await Native.perspectiveCrop(src, flat);
                  const f = meta?.filter || 'original';
                  if (f !== 'original') {
                    const tmp: CamPage = {path: out, originalPath: src, corners: flat, basePath: out, filter: 'original'};
                    out = (await applyReviewFilterTo(tmp, f)).path;
                  }
                  await replacePage(current, pageIdx, out);
                  const pageMeta = [...(current.pageMeta || current.pages.map(() => ({})))];
                  pageMeta[pageIdx] = {original: src, corners: flat, filter: f};
                  updateDoc(current.id, {pageMeta});
                  setShowCrop(false);
                  showToast('تم القص — تقدر تتراجع من زر تراجع');
                } catch (e: any) { Alert.alert('تعذر القص', String(e?.message || e)); }
                finally { setBusy(''); }
              }}>
                <Icon name="crop" size={18} color="#fff" /><Text style={s.primaryBtnText}>تطبيق القص</Text>
              </Pressable>
              <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => setShowCrop(false)}>
                <Text style={{color: t.text, fontWeight: '800'}}>إلغاء</Text>
              </Pressable>
            </View>
          </View>
        </View>
      </Modal>

      <Modal visible={showEnhance && !!current} transparent animationType="slide" onRequestClose={() => setShowEnhance(false)}>
        <View style={s.sheetBackdrop}>
          <View style={[s.sheet, {maxHeight: '94%'}]}>
            <View style={s.sheetHandle} />
            <Text style={s.sheetTitle}>تحسين بريميوم — معاينة قبل التطبيق</Text>
            <ScrollView showsVerticalScrollIndicator={false} contentContainerStyle={{paddingBottom: 6}}>
            <Text style={[s.infoText, {marginBottom: 10}]}>الأصل محفوظ بدون تبوظ. جرّب الوضع والقوة، وقارن قبل/بعد، وبعد التطبيق تقدر تتراجع.</Text>
            {current ? (
              <View style={{borderRadius: 16, overflow: 'hidden', backgroundColor: '#111', height: 300}}>
                <Image
                  source={{uri: 'file://' + (!showBefore && enhancePreviewPath ? enhancePreviewPath : current.pages[pageIdx])}}
                  style={{width: '100%', height: '100%'}} resizeMode="contain" />
                <View style={{position: 'absolute', top: 10, start: 10, backgroundColor: 'rgba(0,0,0,0.65)', borderRadius: 999, paddingHorizontal: 12, paddingVertical: 5}}>
                  <Text style={{color: '#fff', fontWeight: '800', fontSize: 12}}>{showBefore || !enhancePreviewPath ? 'قبل — الأصل' : 'بعد — المعاينة'}</Text>
                </View>
              </View>
            ) : null}
            <View style={{flexDirection: 'row', flexWrap: 'wrap', gap: 8, marginTop: 12}}>
              {[['original','أصلي'],['natural','طبيعي'],['shadow','بدون ظل'],['document','مستند'],['deblur','إزالة ضبابية'],['bw','أبيض وأسود'],['photo','صورة']].map(([key,label]) => (
                <Chip key={key} label={label} active={enhanceMode === key}
                  onPress={() => { setEnhanceMode(key); setShowBefore(false); refreshEnhancePreview(key, enhanceStrength); }} />
              ))}
              <Chip label={showBefore ? 'عرض بعد' : 'مقارنة: قبل'} active={showBefore} onPress={() => setShowBefore(v => !v)} />
            </View>
            <View style={{marginTop: 12}}>
              <Slider label="قوة التحسين" value={enhanceStrength} min={0} max={100}
                color={t.primary} textColor={t.text} subColor={t.sub}
                onChange={(v: number) => setEnhanceStrength(v)} />
            </View>
            <Pressable style={[s.ghostBtn, {marginBottom: 9}]} onPress={() => refreshEnhancePreview(enhanceMode, enhanceStrength)}>
              <Text style={{color: t.text, fontWeight: '800'}}>تحديث المعاينة بالقوة المختارة</Text>
            </Pressable>
            </ScrollView>
            <View style={{flexDirection: 'row', gap: 9, paddingTop: 10}}>
              <Pressable style={[s.primaryBtn, {flex: 1, justifyContent: 'center', marginTop: 0}]} onPress={async () => {
                if (!current) return;
                if (enhanceMode === 'original') { setShowEnhance(false); showToast('الصفحة على أصلها'); return; }
                setBusy('جارٍ تطبيق التحسين…');
                try {
                  const out: string = await Native.enhancePreview(current.pages[pageIdx], enhanceMode, enhanceStrength / 100);
                  await replacePage(current, pageIdx, out);
                  setShowEnhance(false);
                  showToast('تم التحسين — تقدر تتراجع');
                } catch (e: any) { Alert.alert('تعذر التحسين', String(e?.message || e)); }
                finally { setBusy(''); }
              }}>
                <Icon name="check" size={18} color="#fff" /><Text style={s.primaryBtnText}>تطبيق</Text>
              </Pressable>
              <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => setShowEnhance(false)}>
                <Text style={{color: t.text, fontWeight: '800'}}>إلغاء</Text>
              </Pressable>
            </View>
          </View>
        </View>
      </Modal>

      <Modal visible={!!drawMode && (!!current || drawTarget === 'review')} transparent animationType="slide" onRequestClose={() => setDrawMode(null)}>
        <View style={s.sheetBackdrop}>
          <View style={[s.sheet, {maxHeight: '94%'}]}>
            <View style={s.sheetHandle} />
            <Text style={s.sheetTitle}>{drawMode === 'signature' ? 'ارسم توقيعك' : 'رسم وتعليق على الصفحة'}</Text>
            <DrawingPad strokes={strokes} setStrokes={setStrokes}
              color={drawMode === 'signature' ? '#0F2D5A' : '#DC2626'}
              bg={t.card} />
            {drawMode === 'drawing' && (
              <TextInput value={noteText} onChangeText={setNoteText}
                placeholder="نص تعليق اختياري أعلى الصفحة" placeholderTextColor={t.sub} style={s.modalInput} />
            )}
            <View style={{flexDirection: 'row', gap: 9, marginTop: 14}}>
              <Pressable style={[s.primaryBtn, {flex: 1, justifyContent: 'center', marginTop: 0}]} onPress={async () => {
                if (!drawMode) return;
                if (drawTarget === 'doc' && !current) return;
                if (drawTarget === 'review' && !camPages[camSel]) return;
                setBusy('جارٍ الحفظ على الصفحة…');
                try {
                  const json = JSON.stringify(strokes);
                  const sourcePath = drawTarget === 'review' ? camPages[camSel].path : current!.pages[pageIdx];
                  const out: string = await Native.annotateImage(
                    sourcePath, '',
                    drawMode === 'signature' ? json : '',
                    drawMode === 'drawing' ? json : '',
                    drawMode === 'drawing' ? noteText : '');
                  if (drawTarget === 'review') {
                    setCamPages(prev => prev.map((x, i) => i === camSel
                      ? {...x, path: out, basePath: out, filter: 'original'} : x));
                    setReviewFilter('original');
                  } else {
                    await replacePage(current!, pageIdx, out);
                  }
                  setDrawMode(null); setStrokes([]); setNoteText('');
                  showToast('تم الحفظ على الصفحة');
                } catch (e: any) { Alert.alert('تعذر الحفظ', String(e?.message || e)); }
                finally { setBusy(''); }
              }}>
                <Icon name="check" size={18} color="#fff" /><Text style={s.primaryBtnText}>حفظ</Text>
              </Pressable>
              <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => setStrokes([])}>
                <Text style={{color: t.text, fontWeight: '800'}}>مسح</Text>
              </Pressable>
              <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => setDrawMode(null)}>
                <Text style={{color: t.text, fontWeight: '800'}}>إلغاء</Text>
              </Pressable>
            </View>
          </View>
        </View>
      </Modal>

      <Modal visible={showWatermark && (!!current || drawTarget === 'review')} transparent animationType="fade" onRequestClose={() => setShowWatermark(false)}>
        <View style={s.modalBackdrop}>
          <View style={s.modalCard}>
            <Text style={s.modalTitle}>علامة مائية</Text>
            <TextInput value={watermarkText} onChangeText={setWatermarkText}
              placeholder="نص العلامة المائية" placeholderTextColor={t.sub} style={s.modalInput} autoFocus />
            <View style={{flexDirection: 'row', gap: 9, marginTop: 16}}>
              <Pressable style={[s.primaryBtn, {flex: 1, justifyContent: 'center', marginTop: 0}]} onPress={async () => {
                if (drawTarget === 'doc' && !current) return;
                if (drawTarget === 'review' && !camPages[camSel]) return;
                setBusy('جارٍ إضافة العلامة…');
                try {
                  const sourcePath = drawTarget === 'review' ? camPages[camSel].path : current!.pages[pageIdx];
                  const out: string = await Native.annotateImage(
                    sourcePath, watermarkText, '', '', '');
                  if (drawTarget === 'review') {
                    setCamPages(prev => prev.map((x, i) => i === camSel
                      ? {...x, path: out, basePath: out, filter: 'original'} : x));
                    setReviewFilter('original');
                  } else {
                    await replacePage(current!, pageIdx, out);
                  }
                  setShowWatermark(false); showToast('أُضيفت العلامة المائية');
                } catch (e: any) { Alert.alert('تعذر الإضافة', String(e?.message || e)); }
                finally { setBusy(''); }
              }}>
                <Icon name="check" size={18} color="#fff" /><Text style={s.primaryBtnText}>تطبيق</Text>
              </Pressable>
              <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => setShowWatermark(false)}>
                <Text style={{color: t.text, fontWeight: '800'}}>إلغاء</Text>
              </Pressable>
            </View>
          </View>
        </View>
      </Modal>

      {/* ---------- v4.8: WebDAV / folder / eSCL sheet ---------- */}
      <Modal visible={!!syncSheet} transparent animationType="slide" onRequestClose={() => setSyncSheet(null)}>
        <View style={s.sheetBackdrop}>
          <View style={[s.sheet, {maxHeight: '90%'}]}>
            <View style={s.sheetHandle} />
            <Text style={s.sheetTitle}>
              {syncSheet === 'webdav' ? 'مزامنة WebDAV'
                : syncSheet === 'folder' ? 'مجلد الحفظ التلقائي / Inbox'
                : 'سكانر شبكي eSCL / AirScan'}
            </Text>
            <ScrollView showsVerticalScrollIndicator={false}>
              {syncSheet === 'webdav' && (<>
                <Text style={s.infoText}>
                  ارفع مسحك لخادمك انت (Nextcloud / ownCloud / NAS). الرابط يكون رابط مجلد
                  WebDAV نفسه. كلمة المرور بتتخزن مشفرة بمفتاح Android Keystore على الجهاز،
                  ومش بتتسجل في أي مكان تاني.
                </Text>
                <Text style={[s.infoText, {marginTop: 14}]}>رابط مجلد WebDAV</Text>
                <TextInput value={davUrl} onChangeText={setDavUrl} autoCapitalize="none"
                  placeholder="https://example.com/remote.php/dav/files/user/Scans/"
                  placeholderTextColor={t.sub} style={s.modalInput} />
                <Text style={[s.infoText, {marginTop: 10}]}>اسم المستخدم</Text>
                <TextInput value={davUser} onChangeText={setDavUser} autoCapitalize="none"
                  placeholder="username" placeholderTextColor={t.sub} style={s.modalInput} />
                <Text style={[s.infoText, {marginTop: 10}]}>كلمة المرور</Text>
                <TextInput value={davPass} onChangeText={setDavPass} secureTextEntry
                  placeholder={davHasPass ? 'محفوظة مشفرة — اكتب جديدة للتغيير بس' : 'كلمة مرور WebDAV'}
                  placeholderTextColor={t.sub} style={s.modalInput} />
                {davBusy ? <Text style={[s.infoText, {marginTop: 12}]}>{davBusy}</Text> : null}
                <View style={{flexDirection: 'row', gap: 9, marginTop: 16}}>
                  <Pressable style={[s.primaryBtn, {flex: 1, justifyContent: 'center', marginTop: 0}]}
                    onPress={() => davSaveAndMaybeTest(true)}>
                    <Icon name="check" size={18} color="#fff" />
                    <Text style={s.primaryBtnText}>اختبار وحفظ</Text>
                  </Pressable>
                  <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => davSaveAndMaybeTest(false)}>
                    <Text style={{color: t.text, fontWeight: '900'}}>حفظ بس</Text>
                  </Pressable>
                </View>
                <SettingRow icon="share" title="رفع تلقائي عند الحفظ" sub="يرفع PDF القابل للبحث بعد حفظ أي مستند جديد"
                  value={webDavAuto} onToggle={() => setWebDavAuto(v => !v)} />
                {davUrl ? (
                  <Pressable style={[s.ghostBtn, {marginTop: 10}]} onPress={async () => {
                    await Native.webDavClear().catch(() => {});
                    setDavUrl(''); setDavUser(''); setDavPass(''); setDavHasPass(false);
                    setWebDavAuto(false);
                    showToast('اتمسحت إعدادات WebDAV من الجهاز');
                  }}>
                    <Text style={{color: t.danger, fontWeight: '900'}}>مسح إعدادات WebDAV</Text>
                  </Pressable>
                ) : null}
              </>)}
              {syncSheet === 'folder' && (<>
                <Text style={s.infoText}>
                  اختر مجلدًا من جهازك (أو مجلد مزامنة زي Syncthing/Nextcloud): التطبيق يقدر
                  يحفظ فيه نسخة PDF تلقائيًا عند حفظ كل مستند، وأي PDF أو صورة جديدة تحطها
                  فيه تقدر تستوردها من Inbox بضغطة. الاختيار بمنتقي مجلدات النظام، من غير
                  إذن تخزين عام.
                </Text>
                <Text style={[s.infoText, {marginTop: 14}]}>
                  المجلد الحالي: {folderName || 'مش مختار لسه'}
                  {inboxPending > 0 ? ` • ${inboxPending} ملف جديد في Inbox` : ''}
                </Text>
                <View style={{gap: 9, marginTop: 14}}>
                  <Pressable style={[s.primaryBtn, {justifyContent: 'center', marginTop: 0}]}
                    onPress={pickSaveFolder}>
                    <Icon name="folder" size={18} color="#fff" />
                    <Text style={s.primaryBtnText}>{folderName ? 'تغيير المجلد' : 'اختيار المجلد'}</Text>
                  </Pressable>
                  <Pressable style={[s.ghostBtn, {}]} onPress={importFromInbox}>
                    <Text style={{color: t.text, fontWeight: '900'}}>استيراد الجديد من Inbox</Text>
                  </Pressable>
                </View>
                <SettingRow icon="folder" title="حفظ تلقائي في المجلد عند الحفظ"
                  sub="نسخة PDF قابلة للبحث في المجلد بعد حفظ أي مستند جديد"
                  value={autoSaveFolder} onToggle={() => setAutoSaveFolder(v => !v)} />
                {folderName ? (
                  <Pressable style={[s.ghostBtn, {marginTop: 10}]} onPress={async () => {
                    await Native.clearFolder().catch(() => {});
                    setFolderName(''); setAutoSaveFolder(false); setInboxPending(0);
                    showToast('اتلغى ربط المجلد');
                  }}>
                    <Text style={{color: t.danger, fontWeight: '900'}}>إلغاء ربط المجلد</Text>
                  </Pressable>
                ) : null}
              </>)}
              {syncSheet === 'escl' && (<>
                <Text style={s.infoText}>
                  امسح من طابعة/سكانر شبكي بيدعم eSCL أو AirScan على نفس الواي فاي.
                  الاكتشاف تلقائي، ولو ما ظهرش اكتب عنوانه (IP) يدويًا.
                </Text>
                <Pressable style={[s.primaryBtn, {justifyContent: 'center', marginTop: 14}]}
                  onPress={esclDiscoverRun}>
                  <Icon name="search" size={18} color="#fff" />
                  <Text style={s.primaryBtnText}>اكتشاف السكانرات على الشبكة</Text>
                </Pressable>
                {esclList.map(sc => (
                  <Pressable key={sc.baseUrl} style={[s.folderRow, {marginTop: 10}]}
                    onPress={() => esclConnect(sc.baseUrl)}>
                    <View style={[s.toolIcon, {backgroundColor: t.soft}]}>
                      <Icon name="print" size={21} color={t.primaryDark} />
                    </View>
                    <View style={{flex: 1, minWidth: 0}}>
                      <Text style={s.folderName} numberOfLines={1}>{sc.name}</Text>
                      <Text style={s.docMeta} numberOfLines={1}>{sc.baseUrl}</Text>
                    </View>
                    <Icon name="forward" size={18} color={t.sub} />
                  </Pressable>
                ))}
                <Text style={[s.infoText, {marginTop: 16}]}>أو عنوان يدوي</Text>
                <View style={{flexDirection: 'row', gap: 9, alignItems: 'center'}}>
                  <TextInput value={esclHost} onChangeText={setEsclHost} autoCapitalize="none"
                    placeholder="192.168.1.50" placeholderTextColor={t.sub}
                    style={[s.modalInput, {flex: 1}]} />
                  <Pressable style={[s.primaryBtnSmall, {marginTop: 8}]}
                    onPress={() => esclConnect(esclHost)}>
                    <Text style={s.primaryBtnText}>اتصال</Text>
                  </Pressable>
                </View>
                {esclBusy ? <Text style={[s.infoText, {marginTop: 12}]}>{esclBusy}</Text> : null}
                {esclCaps && (<>
                  <Text style={[s.infoTitle, {marginTop: 18}]}>
                    {esclCaps.makeModel || 'سكانر شبكي'}
                  </Text>
                  <Text style={s.infoText}>المصدر</Text>
                  <View style={{flexDirection: 'row', flexWrap: 'wrap', gap: 8, marginTop: 8}}>
                    {esclCaps.platen ? (
                      <Chip label="زجاج (Platen)" active={esclSource === 'Platen'}
                        onPress={() => setEsclSource('Platen')} />
                    ) : null}
                    {esclCaps.feeder ? (
                      <Chip label="مغذي ADF" active={esclSource === 'Feeder'}
                        onPress={() => setEsclSource('Feeder')} />
                    ) : null}
                  </View>
                  <Text style={[s.infoText, {marginTop: 14}]}>الدقة DPI</Text>
                  <View style={{flexDirection: 'row', flexWrap: 'wrap', gap: 8, marginTop: 8}}>
                    {(esclCaps.resolutions || [300]).map((dpi: number) => (
                      <Chip key={dpi} label={String(dpi)} active={esclDpi === dpi}
                        onPress={() => setEsclDpi(dpi)} />
                    ))}
                  </View>
                  <Text style={[s.infoText, {marginTop: 14}]}>اللون</Text>
                  <View style={{flexDirection: 'row', flexWrap: 'wrap', gap: 8, marginTop: 8}}>
                    {(esclCaps.colorModes || ['RGB24']).map((mode: string) => (
                      <Chip key={mode}
                        label={mode === 'RGB24' ? 'ملون' : mode === 'Grayscale8' ? 'رمادي' : 'أبيض وأسود'}
                        active={esclColor === mode} onPress={() => setEsclColor(mode)} />
                    ))}
                  </View>
                  {esclCaps.duplex && esclSource === 'Feeder' ? (
                    <SettingRow icon="layers" title="مسح وجهين Duplex"
                      sub="من المغذي ADF لو السكانر بيدعمه"
                      value={esclDuplex} onToggle={() => setEsclDuplex(v => !v)} />
                  ) : null}
                  <Pressable style={[s.primaryBtn, {justifyContent: 'center', marginTop: 16}]}
                    onPress={esclScanRun}>
                    <Icon name="scan" size={19} color="#fff" />
                    <Text style={s.primaryBtnText}>امسح دلوقتي</Text>
                  </Pressable>
                </>)}
              </>)}
            </ScrollView>
            <Pressable style={[s.ghostBtn, {marginTop: 12}]} onPress={() => setSyncSheet(null)}>
              <Text style={{color: t.text, fontWeight: '800'}}>إغلاق</Text>
            </Pressable>
          </View>
        </View>
      </Modal>

      {/* ---------- v4.8: OCR word-by-word correction ---------- */}
      <Modal visible={!!ocrFixDoc} transparent animationType="slide" onRequestClose={() => setOcrFixDoc(null)}>
        <View style={s.sheetBackdrop}>
          <View style={[s.sheet, {maxHeight: '92%'}]}>
            <View style={s.sheetHandle} />
            <Text style={s.sheetTitle} numberOfLines={1}>مراجعة وتصحيح OCR</Text>
            <Text style={s.infoText}>
              اضغط أي كلمة لتصحيحها — خصوصًا الأرقام والأسماء. الأخضر ثقة عالية،
              الأصفر متوسطة، الأحمر ضعيفة، والأزرق كلمة عدّلتها بنفسك.
              النص المصحح بيظهر في TXT وWord وPDF القابل للبحث.
            </Text>
            {ocrFixDoc && ocrFixDoc.pages.length > 1 ? (
              <ScrollView horizontal showsHorizontalScrollIndicator={false}
                contentContainerStyle={{gap: 8, paddingVertical: 10}}>
                {ocrFixDoc.pages.map((_, i) => (
                  <Chip key={i} label={`صفحة ${i + 1}`} active={ocrFixPage === i}
                    onPress={() => setOcrFixPage(i)} />
                ))}
              </ScrollView>
            ) : null}
            {ocrFixBusy ? (
              <View style={{flexDirection: 'row', alignItems: 'center', gap: 10, paddingVertical: 14}}>
                <ActivityIndicator color={t.primary} />
                <Text style={{color: t.text, fontWeight: '800'}}>{ocrFixBusy}</Text>
              </View>
            ) : null}
            <ScrollView showsVerticalScrollIndicator={false} style={{flexGrow: 0}}>
              {ocrFixDoc ? (
                <Image source={{uri: 'file://' + ocrFixDoc.pages[ocrFixPage]}}
                  style={{width: '100%', height: 190, borderRadius: 14, backgroundColor: t.chip}}
                  resizeMode="contain" />
              ) : null}
              <View style={{flexDirection: 'row', flexWrap: 'wrap', gap: 7, marginTop: 14}}>
                {(ocrFixData[ocrFixPage]?.words || []).map((w, wi) => {
                  const conf = w.c ?? 0.5;
                  const bg = w.edited ? '#DBEAFE'
                    : conf >= 0.85 ? '#DCFCE7' : conf >= 0.6 ? '#FEF3C7' : '#FEE2E2';
                  const fg = w.edited ? '#1D4ED8'
                    : conf >= 0.85 ? '#166534' : conf >= 0.6 ? '#92400E' : '#991B1B';
                  const hasDigit = /[0-9٠-٩]/.test(w.t);
                  return (
                    <Pressable key={wi}
                      onPress={() => setWordEdit({page: ocrFixPage, index: wi, text: w.t})}
                      style={{backgroundColor: bg, borderRadius: 10, paddingHorizontal: 10,
                        paddingVertical: 7, borderWidth: hasDigit ? 1.5 : 0,
                        borderColor: hasDigit ? fg : 'transparent'}}>
                      <Text style={{color: fg, fontWeight: '800', fontSize: 15}}>{w.t}</Text>
                      <Text style={{color: fg, fontSize: 10, fontWeight: '700', textAlign: 'center'}}>
                        {w.edited ? 'معدّلة' : `${Math.round(conf * 100)}%`}
                      </Text>
                    </Pressable>
                  );
                })}
                {!ocrFixBusy && !(ocrFixData[ocrFixPage]?.words?.length) ? (
                  <Text style={s.infoText}>مش شايف كلمات واضحة في الصفحة دي — جرّب إعادة OCR.</Text>
                ) : null}
              </View>
            </ScrollView>
            <View style={{flexDirection: 'row', gap: 9, marginTop: 14}}>
              <Pressable style={[s.primaryBtn, {flex: 1, justifyContent: 'center', marginTop: 0}]}
                onPress={saveOcrFix}>
                <Icon name="check" size={18} color="#fff" />
                <Text style={s.primaryBtnText}>حفظ النص المصحح</Text>
              </Pressable>
              <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={reOcrFixPage}>
                <Text style={{color: t.text, fontWeight: '900'}}>إعادة OCR للصفحة</Text>
              </Pressable>
            </View>
            <Pressable style={[s.ghostBtn, {marginTop: 9}]} onPress={() => setOcrFixDoc(null)}>
              <Text style={{color: t.text, fontWeight: '800'}}>إلغاء بدون حفظ</Text>
            </Pressable>
          </View>
        </View>
      </Modal>

      <Modal visible={!!wordEdit} transparent animationType="fade" onRequestClose={() => setWordEdit(null)}>
        <View style={s.modalBackdrop}>
          <View style={s.modalCard}>
            <Text style={s.modalTitle}>تصحيح الكلمة</Text>
            <TextInput value={wordEdit?.text || ''}
              onChangeText={(txt: string) => setWordEdit(prev => prev ? {...prev, text: txt} : prev)}
              placeholder="الكلمة الصحيحة" placeholderTextColor={t.sub}
              style={s.modalInput} autoFocus />
            <View style={{flexDirection: 'row', gap: 9, marginTop: 16}}>
              <Pressable style={[s.primaryBtn, {flex: 1, justifyContent: 'center', marginTop: 0}]}
                onPress={() => {
                  if (!wordEdit) return;
                  const {page, index, text} = wordEdit;
                  setOcrFixData(prev => prev.map((pg, j) => {
                    if (j !== page || !pg) return pg;
                    const words = pg.words.map((w, k) =>
                      k === index ? {...w, t: text.trim() || w.t, edited: true, c: 1} : w);
                    return {...pg, words};
                  }));
                  setWordEdit(null);
                }}>
                <Icon name="check" size={18} color="#fff" />
                <Text style={s.primaryBtnText}>تثبيت</Text>
              </Pressable>
              <Pressable style={[s.ghostBtn, {flex: 1}]} onPress={() => setWordEdit(null)}>
                <Text style={{color: t.text, fontWeight: '800'}}>إلغاء</Text>
              </Pressable>
            </View>
          </View>
        </View>
      </Modal>


    </View>
  );
}

function styles(t: Theme) {
  return StyleSheet.create({
    root: {flex: 1, backgroundColor: t.bg, direction: 'rtl'},
    hero: {width: '100%', alignSelf: 'stretch', backgroundColor: t.header, paddingTop: 22, paddingHorizontal: 18, paddingBottom: 22, borderBottomLeftRadius: 30, borderBottomRightRadius: 30, shadowColor: t.primaryDark, shadowOpacity: 0.35, shadowRadius: 18, shadowOffset: {width: 0, height: 8}, elevation: 8},
    heroGreeting: {color: t.onHeader, fontSize: 13.5, lineHeight: 20, fontWeight: '700', textAlign: 'right'},
    heroTitle: {color: '#fff', fontSize: 22, lineHeight: 30, fontWeight: '900', textAlign: 'right', marginTop: 2},
    heroSub: {color: t.onHeader, fontSize: 12.5, lineHeight: 19, marginTop: 3, textAlign: 'right'},
    heroLogo: {width: 58, height: 58, borderRadius: 19, backgroundColor: 'rgba(255,255,255,0.16)', borderWidth: 1, borderColor: 'rgba(255,255,255,0.35)', alignItems: 'center', justifyContent: 'center'},
    screenHero: { width: '100%', alignSelf: 'stretch', backgroundColor: t.header, borderRadius: 26, paddingHorizontal: 20, paddingVertical: 20, marginBottom: 16, shadowColor: t.primaryDark, shadowOpacity: 0.3, shadowRadius: 14, shadowOffset: {width: 0, height: 6}, elevation: 6},
    screenHeroTitle: {color: '#fff', fontSize: 25, fontWeight: '900', textAlign: 'right'},
    screenHeroSub: {color: t.onHeader, fontSize: 13, marginTop: 4, textAlign: 'right'},
    headerRow: {flexDirection: 'row', alignItems: 'center', gap: 12},
    headerTitle: {color: t.text, fontSize: 21, fontWeight: '900', textAlign: 'right'},
    headerSub: {color: t.sub, fontSize: 12.5, marginTop: 2, textAlign: 'right'},
    headerIconBtn: {width: 40, height: 40, borderRadius: 20, backgroundColor: t.chip, alignItems: 'center', justifyContent: 'center'},
    searchBox: {flexDirection: 'row', alignItems: 'center', gap: 9, backgroundColor: t.card, borderRadius: 999, paddingHorizontal: 16, height: 50, marginTop: 16, shadowColor: '#000', shadowOpacity: 0.18, shadowRadius: 12, shadowOffset: {width: 0, height: 5}, elevation: 5},
    searchInput: {flex: 1, color: t.text, fontSize: 15, textAlign: 'right', padding: 0},
    statsRow: {flexDirection: 'row', alignItems: 'center', marginTop: 18, backgroundColor: 'rgba(255,255,255,0.13)', borderWidth: 1, borderColor: 'rgba(255,255,255,0.22)', borderRadius: 20, paddingVertical: 14, paddingHorizontal: 4},
    stat: {flex: 1, alignItems: 'center'},
    statNum: {color: '#fff', fontSize: 19, lineHeight: 25, fontWeight: '900', textAlign: 'center'},
    statLbl: {color: t.onHeader, fontSize: 12, lineHeight: 18, marginTop: 1, textAlign: 'center'},
    statDivider: {width: 1, height: 30, backgroundColor: 'rgba(255,255,255,0.22)'},
    chipsBar: {flexGrow: 0, marginTop: 12},
    chipsContent: {paddingHorizontal: 16, gap: 8, direction: 'rtl'},
    chip: {paddingHorizontal: 17, paddingVertical: 9, borderRadius: 999, alignItems: 'center', justifyContent: 'center', backgroundColor: t.card, borderWidth: 1, borderColor: t.line, shadowColor: '#000', shadowOpacity: 0.05, shadowRadius: 6, shadowOffset: {width: 0, height: 2}, elevation: 1},
    chipText: {color: t.text, fontSize: 13.5, fontWeight: '700', lineHeight: 19},
    toolbar: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', paddingHorizontal: 16, paddingTop: 12, paddingBottom: 4},
    toolbarTitle: {color: t.text, fontSize: 16, fontWeight: '800'},
    iconBtn: {width: 40, height: 40, borderRadius: 13, backgroundColor: t.card, borderWidth: 1, borderColor: t.line, alignItems: 'center', justifyContent: 'center'},
    empty: {flex: 1, alignItems: 'center', justifyContent: 'flex-start', paddingTop: 30, paddingHorizontal: 36, paddingBottom: 175},
    emptyTitle: {color: t.text, fontSize: 22, fontWeight: '900', marginTop: 16},
    emptySub: {color: t.sub, fontSize: 14, lineHeight: 22, textAlign: 'center', marginTop: 8},
    primaryBtn: {flexDirection: 'row', alignItems: 'center', gap: 8, backgroundColor: t.primary, borderRadius: 999, paddingHorizontal: 22, paddingVertical: 14, marginTop: 18, shadowColor: t.primaryDark, shadowOpacity: 0.35, shadowRadius: 12, shadowOffset: {width: 0, height: 6}, elevation: 5},
    primaryBtnSmall: {flexDirection: 'row', alignItems: 'center', gap: 7, backgroundColor: t.primary, borderRadius: 14, paddingHorizontal: 16, paddingVertical: 12},
    primaryBtnText: {color: '#fff', fontSize: 15, fontWeight: '800'},
    ghostBtn: {alignItems: 'center', justifyContent: 'center', borderRadius: 15, paddingVertical: 13, backgroundColor: t.chip},
    docCard: {flex: 1, backgroundColor: t.card, borderRadius: 22, padding: 10, marginBottom: 14, borderWidth: 1, borderColor: t.line, shadowColor: '#0B1F1A', shadowOpacity: 0.10, shadowRadius: 16, shadowOffset: {width: 0, height: 7}, elevation: 4},
    docThumb: {width: '100%', height: (W - 40) / 2 * 1.18, borderRadius: 16, backgroundColor: t.chip},
    pageBadge: {position: 'absolute', top: 18, left: 18, backgroundColor: 'rgba(8,31,27,0.78)', borderRadius: 999, paddingHorizontal: 9, paddingVertical: 4},
    pageBadgeText: {color: '#fff', fontSize: 11.5, fontWeight: '800'},
    favBadge: {position: 'absolute', top: 18, right: 18, width: 26, height: 26, borderRadius: 13, backgroundColor: 'rgba(255,255,255,0.92)', alignItems: 'center', justifyContent: 'center'},
    docTitle: {color: t.text, fontSize: 15, fontWeight: '800', marginTop: 10, textAlign: 'right'},
    docMeta: {color: t.sub, fontSize: 12, lineHeight: 17, marginTop: 2, textAlign: 'right'},
    docRow: {flexDirection: 'row', alignItems: 'center', gap: 12, backgroundColor: t.card, borderRadius: 19, padding: 11, marginBottom: 10, borderWidth: 1, borderColor: t.line, shadowColor: '#0B1F1A', shadowOpacity: 0.07, shadowRadius: 12, shadowOffset: {width: 0, height: 5}, elevation: 3},
    docRowThumb: {width: 52, height: 66, borderRadius: 8, backgroundColor: t.chip, borderWidth: 1, borderColor: t.line},
    screenTitle: {color: t.text, fontSize: 24, fontWeight: '900', textAlign: 'right'},
    screenSub: {color: t.sub, fontSize: 13, marginTop: 3, marginBottom: 13, textAlign: 'right'},
    folderRow: {flexDirection: 'row', alignItems: 'center', gap: 13, backgroundColor: t.card, borderRadius: 20, padding: 14, marginBottom: 11, borderWidth: 1, borderColor: t.line, shadowColor: '#0B1F1A', shadowOpacity: 0.07, shadowRadius: 12, shadowOffset: {width: 0, height: 5}, elevation: 3},
    folderName: {color: t.text, fontSize: 15.5, fontWeight: '800', textAlign: 'right'},
    addFolderBox: {flexDirection: 'row', gap: 10, marginTop: 8},
    addFolderInput: {flex: 1, backgroundColor: t.card, borderWidth: 1, borderColor: t.line, borderRadius: 14, paddingHorizontal: 14, color: t.text, textAlign: 'right', height: 48},
    settingRow: {flexDirection: 'row', alignItems: 'center', gap: 13, backgroundColor: t.card, borderRadius: 20, padding: 14, marginBottom: 11, borderWidth: 1, borderColor: t.line, shadowColor: '#0B1F1A', shadowOpacity: 0.07, shadowRadius: 12, shadowOffset: {width: 0, height: 5}, elevation: 3},
    switchTrack: {direction: 'ltr', flexShrink: 0, width: 52, height: 31, borderRadius: 16, backgroundColor: t.chip, justifyContent: 'center', paddingHorizontal: 4, borderWidth: 1, borderColor: t.line},
    switchThumb: {width: 22, height: 22, borderRadius: 11, backgroundColor: '#fff', shadowColor: '#000', shadowOpacity: 0.18, shadowRadius: 4, elevation: 2},
    infoCard: {backgroundColor: t.card, borderRadius: 21, padding: 16, marginBottom: 12, borderWidth: 1, borderColor: t.line, shadowColor: '#0B1F1A', shadowOpacity: 0.07, shadowRadius: 12, shadowOffset: {width: 0, height: 5}, elevation: 3},
    infoTitle: {color: t.text, fontSize: 15.5, fontWeight: '900', textAlign: 'right'},
    infoText: {color: t.sub, fontSize: 13, lineHeight: 20, marginTop: 5, textAlign: 'right'},
    subHeader: {flexDirection: 'row', alignItems: 'center', gap: 10, paddingHorizontal: 14, paddingTop: 14, paddingBottom: 8},
    subHeaderTitle: {color: t.text, fontSize: 18, fontWeight: '900', textAlign: 'right'},
    pageCard: {flex: 1, backgroundColor: t.card, borderRadius: 20, padding: 8, marginBottom: 14, borderWidth: 1, borderColor: t.line, shadowColor: '#0B1F1A', shadowOpacity: 0.10, shadowRadius: 14, shadowOffset: {width: 0, height: 6}, elevation: 4},
    pageThumb: {width: '100%', height: (W - 40) / 2 * 1.25, borderRadius: 12, backgroundColor: t.chip},
    pageNum: {position: 'absolute', bottom: 16, left: 16, minWidth: 26, height: 26, borderRadius: 13, backgroundColor: t.primary, alignItems: 'center', justifyContent: 'center', paddingHorizontal: 7},
    pageNumText: {color: '#fff', fontSize: 12.5, fontWeight: '900'},
    docActions: {flexDirection: 'row', flexWrap: 'wrap', justifyContent: 'space-around', backgroundColor: t.card, borderTopLeftRadius: 24, borderTopRightRadius: 24, borderTopWidth: 1, borderTopColor: t.line, paddingVertical: 12, paddingHorizontal: 6, shadowColor: '#000', shadowOpacity: 0.10, shadowRadius: 14, shadowOffset: {width: 0, height: -4}, elevation: 8},
    toolBtn: {alignItems: 'center', width: W / 5 - 8, paddingVertical: 6},
    toolIcon: {width: 47, height: 47, borderRadius: 16, alignItems: 'center', justifyContent: 'center'},
    toolLabel: {color: t.text, fontSize: 12, fontWeight: '700', marginTop: 6},
    editImageWrap: {flex: 1, marginHorizontal: 16, marginVertical: 8, borderRadius: 24, overflow: 'hidden', backgroundColor: t.card, borderWidth: 1, borderColor: t.line, shadowColor: '#0B1F1A', shadowOpacity: 0.12, shadowRadius: 16, shadowOffset: {width: 0, height: 7}, elevation: 5},
    editImage: {flex: 1, width: '100%'},
    filterRow: {paddingHorizontal: 14, gap: 10, paddingVertical: 8, direction: 'rtl'},
    filterCard: {alignItems: 'center', width: 84},
    filterThumb: {width: 84, height: 84, borderRadius: 15, backgroundColor: t.chip, borderWidth: 2, borderColor: t.line},
    filterLabel: {color: t.text, fontSize: 13, fontWeight: '800', marginTop: 7},
    filterHint: {color: t.sub, fontSize: 11, marginTop: 1},
    tabBar: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-around', backgroundColor: t.card, borderWidth: 1, borderColor: t.line, borderRadius: 27, marginHorizontal: 14, marginBottom: 12, paddingTop: 8, paddingBottom: 9, paddingHorizontal: 6, shadowColor: '#0B1F1A', shadowOpacity: 0.14, shadowRadius: 18, shadowOffset: {width: 0, height: 8}, elevation: 10},
    tabIconWrap: {width: 54, height: 32, borderRadius: 16, overflow: 'hidden', alignItems: 'center', justifyContent: 'center'},
    tabBtn: {flex: 1, alignItems: 'center', gap: 3, minWidth: 0},
    tabLabel: {color: t.sub, fontSize: 12, lineHeight: 17},
    fabWrap: {position: 'absolute', bottom: 34, alignSelf: 'center', zIndex: 20},
    fab: {width: 64, height: 64, borderRadius: 32, overflow: 'hidden', backgroundColor: t.primary, alignItems: 'center', justifyContent: 'center', borderWidth: 4, borderColor: t.card, shadowColor: t.primaryDark, shadowOpacity: 0.5, shadowRadius: 16, shadowOffset: {width: 0, height: 8}, elevation: 10},
    importFab: {position: 'absolute', bottom: 154, left: 18, width: 50, height: 50, borderRadius: 18, backgroundColor: t.card, borderWidth: 1, borderColor: t.line, alignItems: 'center', justifyContent: 'center', shadowColor: '#0B1F1A', shadowOpacity: 0.14, shadowRadius: 12, shadowOffset: {width: 0, height: 5}, elevation: 6, zIndex: 19},
    busyOverlay: {position: 'absolute', top: 0, left: 0, right: 0, bottom: 0, backgroundColor: 'rgba(4,20,17,0.45)', alignItems: 'center', justifyContent: 'center', zIndex: 50},
    busyCard: {backgroundColor: t.card, borderRadius: 20, paddingHorizontal: 30, paddingVertical: 24, alignItems: 'center', gap: 14},
    busyText: {color: t.text, fontSize: 15, fontWeight: '800'},
    toast: {position: 'absolute', bottom: 132, alignSelf: 'center', backgroundColor: t.header, borderRadius: 999, paddingHorizontal: 18, paddingVertical: 11, zIndex: 60},
    toastText: {color: '#fff', fontSize: 13.5, fontWeight: '700'},
    sheetBackdrop: {flex: 1, direction: 'rtl', backgroundColor: 'rgba(4,20,17,0.45)', justifyContent: 'flex-end'},
    sheet: {backgroundColor: t.card, borderTopLeftRadius: 30, borderTopRightRadius: 30, padding: 20, paddingBottom: 30},
    sheetHandle: {width: 44, height: 5, borderRadius: 3, backgroundColor: t.line, alignSelf: 'center', marginBottom: 14},
    sheetTitle: {color: t.text, fontSize: 17, fontWeight: '900', marginBottom: 10, textAlign: 'right'},
    sheetRow: {flexDirection: 'row', alignItems: 'center', gap: 13, paddingVertical: 14, borderBottomWidth: 1, borderBottomColor: t.line},
    sheetRowText: {flex: 1, color: t.text, fontSize: 15, fontWeight: '700', textAlign: 'right'},
    modalBackdrop: {flex: 1, direction: 'rtl', backgroundColor: 'rgba(4,20,17,0.45)', alignItems: 'center', justifyContent: 'center', padding: 22},
    modalCard: {width: '100%', backgroundColor: t.card, borderRadius: 26, padding: 20},
    modalTitle: {color: t.text, fontSize: 17, fontWeight: '900', textAlign: 'right'},
    modalInput: {backgroundColor: t.chip, borderRadius: 14, paddingHorizontal: 14, height: 52, color: t.text, fontSize: 15, textAlign: 'right', marginTop: 14},
    ocrText: {color: t.text, fontSize: 14.5, lineHeight: 24, textAlign: 'right'},
    sectionHead: {flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', paddingHorizontal: 16, paddingTop: 18, paddingBottom: 10},
    sectionTitle: {color: t.text, fontSize: 17, fontWeight: '900', textAlign: 'right'},
    sectionLink: {fontSize: 13, fontWeight: '800'},
    quickCard: {flexDirection: 'row', flexWrap: 'wrap', backgroundColor: t.card, borderRadius: 24, marginHorizontal: 14,
      paddingVertical: 14, paddingHorizontal: 6, borderWidth: 1, borderColor: t.line,
      shadowColor: '#0B1F1A', shadowOpacity: 0.07, shadowRadius: 12, shadowOffset: {width: 0, height: 5}, elevation: 3},
    quickItem: {width: '25%', alignItems: 'center', paddingVertical: 10, paddingHorizontal: 2},
    circleIcon: {width: 54, height: 54, borderRadius: 27, alignItems: 'center', justifyContent: 'center',
      shadowColor: '#000', shadowOpacity: 0.18, shadowRadius: 8, shadowOffset: {width: 0, height: 4}, elevation: 4},
    circleIconSmall: {width: 48, height: 48, borderRadius: 24, alignItems: 'center', justifyContent: 'center',
      shadowColor: '#000', shadowOpacity: 0.16, shadowRadius: 7, shadowOffset: {width: 0, height: 3}, elevation: 3},
    quickLabel: {color: t.text, fontSize: 12.5, fontWeight: '800', marginTop: 7, textAlign: 'center', lineHeight: 17, minHeight: 34},
    toolGridCard: {flexDirection: 'row', flexWrap: 'wrap', backgroundColor: t.card, borderRadius: 24,
      paddingVertical: 14, paddingHorizontal: 6, borderWidth: 1, borderColor: t.line,
      shadowColor: '#0B1F1A', shadowOpacity: 0.07, shadowRadius: 12, shadowOffset: {width: 0, height: 5}, elevation: 3},
    toolGridItem: {width: '25%', alignItems: 'center', paddingVertical: 10, paddingHorizontal: 2},
    toolGridLabel: {color: t.text, fontSize: 12.5, fontWeight: '800', marginTop: 7, textAlign: 'center', lineHeight: 16, minHeight: 32},
    docPrimaryBar: {flexDirection: 'row', backgroundColor: t.card, marginHorizontal: 14, marginTop: 6, marginBottom: 4,
      borderRadius: 22, paddingVertical: 12, paddingHorizontal: 4, borderWidth: 1, borderColor: t.line,
      shadowColor: '#0B1F1A', shadowOpacity: 0.07, shadowRadius: 12, shadowOffset: {width: 0, height: 5}, elevation: 3},
    docPrimaryItem: {flex: 1, alignItems: 'center', paddingHorizontal: 1},
    docPrimaryLabel: {color: t.text, fontSize: 12, fontWeight: '800', marginTop: 6, textAlign: 'center'},
    docActionsScroll: {flexGrow: 0, backgroundColor: t.card, borderTopLeftRadius: 24, borderTopRightRadius: 24,
      borderTopWidth: 1, borderTopColor: t.line, shadowColor: '#000', shadowOpacity: 0.10,
      shadowRadius: 14, shadowOffset: {width: 0, height: -4}, elevation: 8},
    docActionsRow: {flexDirection: 'row', alignItems: 'flex-start', paddingVertical: 10, paddingHorizontal: 8, direction: 'rtl'},
    reviewTitleInput: {flex: 1, minWidth: 0, height: 46, borderRadius: 14, borderWidth: 1,
      paddingHorizontal: 13, fontSize: 15, fontWeight: '800', textAlign: 'right'},
  });
}
