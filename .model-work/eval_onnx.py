import numpy as np, math, onnxruntime as ort
exec(open("eval_models.py").read().split("models =")[0].split("def run")[0])
for name,path in [("SA24-ONNX","sa24.onnx"),("T8-ONNX","t8.onnx")]:
    sess=ort.InferenceSession(path,providers=["CPUExecutionProvider"])
    print(name)
    for k in ["cloth","dark","keyboard","shadow","white","nodoc"]:
        img,quad=scene(k)
        a=np.asarray(img.resize((256,256)),dtype=np.float32)/255.0
        y=sess.run(None,{"img":a.transpose(2,0,1)[None]})[0][0]
        corners=[];peaks=[]
        for c in range(4):
            h=y[c];idx=np.argmax(h);yy,xx=divmod(idx,h.shape[1])
            corners.append((xx/h.shape[1]*S,yy/h.shape[0]*S));peaks.append(float(h[yy,xx]))
        if k=="nodoc": print(f"  {k}: peak={max(peaks):.3f}");continue
        err=np.mean([math.hypot(c[0]-q[0],c[1]-q[1]) for c,q in zip(corners,quad)])
        print(f"  {k}: err={err:.1f} peak={min(peaks):.2f}")
