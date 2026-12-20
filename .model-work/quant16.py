from ai_edge_quantizer import quantizer, qtyping
q = quantizer.Quantizer("out_sa24f/sa24_fixed_float32.tflite")
q.add_weight_only_config(regex=".*", operation_name=qtyping.TFLOperationName.ALL_SUPPORTED, num_bits=16)
result = q.quantize()
result.export_model("sa24_w16.tflite", overwrite=True)
print("done")
