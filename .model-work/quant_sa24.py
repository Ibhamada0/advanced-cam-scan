from ai_edge_quantizer import quantizer
from ai_edge_quantizer.recipe import dynamic_wi8c_afp32
q = quantizer.Quantizer("out_sa24_dr/sa24_float32.tflite")
q.load_quantization_recipe(dynamic_wi8c_afp32())
result = q.quantize()
result.export_model("sa24_int8.tflite", overwrite=True)
print("done")
