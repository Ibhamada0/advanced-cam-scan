from ai_edge_quantizer import quantizer, qtyping
for name, regex in [("sa24_mix_s3", ".*stages_3.*"),
                    ("sa24_mix_s23", ".*stages_[23].*")]:
    q = quantizer.Quantizer("out_sa24f/sa24_fixed_float32.tflite")
    q.add_dynamic_config(regex=regex, operation_name=qtyping.TFLOperationName.ALL_SUPPORTED, num_bits=8)
    q.quantize().export_model(f"{name}.tflite", overwrite=True)
    print(name, "ok")
