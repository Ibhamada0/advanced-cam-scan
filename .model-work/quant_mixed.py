from ai_edge_quantizer import quantizer, qtyping
for name, regex in [("sa24_mix_backbone", ".*backbone.*"),
                    ("sa24_mix_notneck", "^(?!.*(neck|head)).*$")]:
    q = quantizer.Quantizer("out_sa24f/sa24_fixed_float32.tflite")
    q.add_dynamic_config(regex=regex, operation_name=qtyping.TFLOperationName.ALL_SUPPORTED, num_bits=8)
    q.quantize().export_model(f"{name}.tflite", overwrite=True)
    print(name, "ok")
