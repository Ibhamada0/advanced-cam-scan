from ai_edge_quantizer import quantizer
import ai_edge_quantizer.recipe as R
for name in ["dynamic_wi8_afp32","dynamic_wi8c_hr_afp32","weight_only_wi8_afp32"]:
    try:
        q = quantizer.Quantizer("out_sa24f/sa24_fixed_float32.tflite")
        q.load_quantization_recipe(getattr(R, name)())
        q.quantize().export_model(f"sa24_{name}.tflite", overwrite=True)
        print(name, "ok")
    except Exception as e:
        print(name, "FAIL", e)
