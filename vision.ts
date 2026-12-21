/**
 * Optional on-device visual understanding (v4.10):
 * LiquidAI LFM2.5-VL-450M (GGUF Q4_K_M + mmproj Q8_0) running fully
 * offline through llama.rn (llama.cpp, MIT). The ~317MiB pack is
 * downloaded once by explicit user action from Settings — it is NOT
 * inside the APK and nothing here loads at app launch: llama.rn is
 * required lazily on first use and every failure is caught so the
 * rest of the app keeps working without it.
 *
 * Model license: LFM Open License v1.0 (Liquid AI).
 */
import {NativeModules} from 'react-native';

const Native = NativeModules.ScanNative;

export type VisionStatus = {
  arm64: boolean;
  installed: boolean;
  verified: boolean;
  enabled: boolean;
  downloading: boolean;
  downloadedBytes: number;
  installedBytes: number;
  totalApproxBytes: number;
  modelPath: string;
  mmprojPath: string;
};

export type VisionTask = 'understand' | 'summarize' | 'translate' | 'extract' | 'ask';

export const VISION_TASKS: {key: VisionTask; label: string; prompt: string}[] = [
  {
    key: 'understand',
    label: 'فهم الصفحة',
    prompt:
      'اشرح محتوى هذه الصفحة بالعربية باختصار واضح: نوع المستند، أهم المعلومات، وأي جداول أو توقيعات أو أختام ظاهرة.',
  },
  {
    key: 'summarize',
    label: 'تلخيص',
    prompt: 'لخّص نص هذه الصفحة بالعربية في نقاط قصيرة، مع الحفاظ على الأسماء والتواريخ كما هي.',
  },
  {
    key: 'translate',
    label: 'ترجمة',
    prompt:
      'ترجم نص هذه الصفحة: إن كان عربيًا ترجمه إلى الإنجليزية، وإن كان إنجليزيًا ترجمه إلى العربية. أخرج الترجمة فقط.',
  },
  {
    key: 'extract',
    label: 'استخراج بيانات',
    prompt:
      'استخرج البيانات المنظمة من هذه الصفحة (الأسماء، التواريخ، الأرقام، العناوين، المبالغ) في قائمة واضحة بالعربية، واكتب «غير ظاهر» لما لا يظهر.',
  },
];

let context: any = null;
let contextKey = '';
let busy = false;

export async function visionStatus(): Promise<VisionStatus | null> {
  try {
    return await Native.visionStatus();
  } catch (e) {
    return null;
  }
}

async function ensureContext(status: VisionStatus): Promise<any> {
  const key = status.modelPath + '|' + status.mmprojPath;
  if (context && contextKey === key) return context;
  if (context) {
    try { await context.release(); } catch (e) {}
    context = null;
    contextKey = '';
  }
  // Lazy require: the native engine must never load at app launch,
  // and a missing/broken native lib must not take the app down.
  let initLlama: any;
  try {
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    initLlama = require('llama.rn').initLlama;
  } catch (e: any) {
    throw new Error('محرك الفهم البصري غير متاح على هذا الجهاز: ' + String(e?.message || e));
  }
  const ctx = await initLlama({
    model: status.modelPath,
    n_ctx: 4096,
    n_gpu_layers: 0, // CPU only: OpenCL path is limited to some Adreno/Q4_0 combos
    ctx_shift: false, // required for multimodal
    use_mmap: true,
  });
  const ok = await ctx.initMultimodal({
    path: status.mmprojPath,
    use_gpu: false,
    image_min_tokens: 32,
    image_max_tokens: 256,
  });
  if (!ok) {
    try { await ctx.release(); } catch (e) {}
    throw new Error('تعذر تهيئة جزء الرؤية (mmproj) في النموذج');
  }
  const support = await ctx.getMultimodalSupport().catch(() => null);
  if (support && !support.vision) {
    try { await ctx.release(); } catch (e) {}
    throw new Error('النموذج المنزّل لا يدعم الرؤية على هذا الجهاز');
  }
  context = ctx;
  contextKey = key;
  return ctx;
}

export async function releaseVision(): Promise<void> {
  if (context) {
    try { await context.release(); } catch (e) {}
    context = null;
    contextKey = '';
  }
}

export function visionBusy(): boolean {
  return busy;
}

/**
 * Run one visual task on one page, fully offline. [onToken] receives
 * streamed partial text. Throws an Arabic, user-facing Error.
 */
export async function runVisionTask(
  pagePath: string,
  task: VisionTask,
  question: string,
  onToken?: (partial: string) => void,
): Promise<string> {
  if (busy) throw new Error('فيه مهمة فهم بصري شغالة بالفعل — استنى لما تخلص');
  const status = await visionStatus();
  if (!status) throw new Error('تعذر قراءة حالة حزمة الفهم البصري');
  if (!status.arm64) {
    throw new Error('الفهم البصري الذكي يحتاج معالج arm64 (64-بت) — جهازك الحالي غير مدعوم');
  }
  if (!status.installed) {
    throw new Error('حزمة الفهم البصري لسه ما اتنزلتش — نزّلها من الإعدادات الأول');
  }
  if (!status.enabled) {
    throw new Error('فعّل «الفهم البصري الذكي» من الإعدادات الأول');
  }
  busy = true;
  try {
    const imagePath: string = await Native.visionPrepareImage(pagePath);
    const ctx = await ensureContext(status);
    const taskPrompt =
      task === 'ask'
        ? question.trim() || 'ماذا ترى في هذه الصفحة؟'
        : VISION_TASKS.find(t => t.key === task)?.prompt || VISION_TASKS[0].prompt;
    const result = await ctx.completion(
      {
        messages: [
          {
            role: 'system',
            content:
              'أنت مساعد مستندات يعمل على الجهاز. أجب بالعربية ما لم يُطلب غير ذلك، وكن دقيقًا ومختصرًا. لا تخترع أرقامًا أو أسماء غير ظاهرة في الصورة.',
          },
          {
            role: 'user',
            content: [
              {type: 'text', text: taskPrompt},
              {type: 'image_url', image_url: {url: 'file://' + imagePath}},
            ],
          },
        ],
        n_predict: 640,
        temperature: 0.1,
        min_p: 0.15,
        penalty_repeat: 1.05,
        stop: ['<|im_end|>', '</s>'],
      },
      onToken
        ? (data: any) => {
            try { onToken(String(data?.token || '')); } catch (e) {}
          }
        : undefined,
    );
    const text = String(result?.content || result?.text || '').trim();
    if (!text) throw new Error('النموذج ما طلعش نتيجة — جرّب صفحة أوضح أو مهمة تانية');
    return text;
  } catch (e: any) {
    // A native failure may have poisoned the context; drop it so the
    // next attempt starts clean instead of failing forever.
    await releaseVision();
    if (e instanceof Error && /[\u0600-\u06FF]/.test(e.message)) throw e;
    throw new Error('تعذر تشغيل الفهم البصري: ' + String(e?.message || e));
  } finally {
    busy = false;
  }
}

export async function stopVision(): Promise<void> {
  try { await context?.stopCompletion(); } catch (e) {}
}
