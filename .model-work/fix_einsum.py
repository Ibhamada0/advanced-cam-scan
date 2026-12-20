import onnx, sys
from onnx import helper, TensorProto
src, dst = sys.argv[1], sys.argv[2]
m = onnx.load(src)
nodes = []
for n in m.graph.node:
    if n.op_type == "Einsum":
        w, x = n.input[0], n.input[1]
        shape_name = n.name + "/wshape"
        m.graph.initializer.append(helper.make_tensor(shape_name, TensorProto.INT64, [5], [-1, 1, 1, 1, 1]))
        nodes.append(helper.make_node("Reshape", [w, shape_name], [n.name + "/wr"], n.name + "/Reshape"))
        nodes.append(helper.make_node("Mul", [n.name + "/wr", x], [n.name + "/mul"], n.name + "/Mul"))
        axes_name = n.name + "/axes"
        m.graph.initializer.append(helper.make_tensor(axes_name, TensorProto.INT64, [1], [0]))
        nodes.append(helper.make_node("ReduceSum", [n.name + "/mul", axes_name], list(n.output), n.name + "/ReduceSum", keepdims=0))
    else:
        nodes.append(n)
del m.graph.node[:]
m.graph.node.extend(nodes)
onnx.checker.check_model(m)
onnx.save(m, dst)
print(dst, "ok")
