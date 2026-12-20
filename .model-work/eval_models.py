import numpy as np, time, math
from PIL import Image, ImageDraw
from ai_edge_litert.interpreter import Interpreter

rng = np.random.default_rng(7)
S = 512
def scene(kind):
    img = Image.new("RGB", (S, S), (90, 70, 60)); d = ImageDraw.Draw(img)
    if kind == "cloth":
        for y in range(0, S, 24):
            for x in range(0, S, 24):
                c = tuple(rng.integers(60, 170, 3)); d.rectangle([x, y, x+23, y+23], fill=tuple(int(v) for v in c))
    elif kind == "dark":
        img = Image.new("RGB", (S, S), (35, 35, 40)); d = ImageDraw.Draw(img)
    elif kind == "keyboard":
        img = Image.new("RGB", (S, S), (45, 45, 50)); d = ImageDraw.Draw(img)
        for y in range(0, S, 42):
            for x in range(0, S, 42):
                d.rounded_rectangle([x+3, y+3, x+39, y+39], 5, fill=(70, 70, 78))
    elif kind == "white":
        img = Image.new("RGB", (S, S), (240, 240, 238)); d = ImageDraw.Draw(img)
    elif kind == "shadow":
        for x in range(S):
            v = int(60 + 120 * x / S); d.line([(x, 0), (x, S)], fill=(v, v-10, v-20))
    quad = [(110, 80), (420, 60), (450, 440), (80, 460)]
    if kind != "nodoc":
        d.polygon(quad, fill=(245, 244, 240))
        for i in range(14):
            y = 120 + i * 22
            d.line([(140, y), (390, y - 8)], fill=(120, 120, 120), width=3)
    return img, quad

def run(path, img):
    it = Interpreter(model_path=path, num_threads=3); it.allocate_tensors()
    inp = it.get_input_details()[0]; out = it.get_output_details()[0]
    a = np.asarray(img.resize((256, 256)), dtype=np.float32) / 255.0
    # NHWC or NCHW?
    if inp["shape"][1] == 3:
        x = a.transpose(2, 0, 1)[None]
    else:
        x = a[None]
    it.set_tensor(inp["index"], x.astype(inp["dtype"]))
    t0 = time.perf_counter(); it.invoke(); dt = (time.perf_counter() - t0) * 1000
    y = it.get_tensor(out["index"])[0]
    if y.shape[0] == 4: y = y.transpose(1, 2, 0)
    corners, peaks = [], []
    for c in range(4):
        h = y[:, :, c]; idx = np.argmax(h); yy, xx = divmod(idx, h.shape[1])
        corners.append((xx / h.shape[1] * S, yy / h.shape[0] * S)); peaks.append(float(h[yy, xx]))
    return corners, peaks, dt

models = {
    "LC100": "../android/app/src/main/assets/docaligner_lcnet100.tflite",
    "T8-INT8": "t8_int8.tflite",
    "SA24-INT8": "sa24_int8.tflite",
    "SA24-MIX": "sa24_mix_s23.tflite",
}
kinds = ["cloth", "dark", "keyboard", "shadow", "white", "nodoc"]
for name, path in models.items():
    errs, times = [], []
    print(f"\n{name}")
    for k in kinds:
        img, quad = scene(k)
        corners, peaks, dt = run(path, img); times.append(dt)
        if k == "nodoc":
            print(f"  {k}: peak={max(peaks):.3f} (reject if low) {dt:.0f}ms"); continue
        err = np.mean([math.hypot(c[0]-q[0], c[1]-q[1]) for c, q in zip(corners, quad)])
        errs.append(err)
        print(f"  {k}: err={err:.1f}px/512 peak={min(peaks):.2f} {dt:.0f}ms")
    print(f"  mean err={np.mean(errs):.1f}px  mean time={np.mean(times):.0f}ms (VM CPU)")
