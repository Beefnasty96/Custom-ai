"""Writes stand-ins for the video model's parts, for the tests: the real wrapper files with simple sums in place of the compiled parts.

Usage: python make_video_test_parts.py <folder with the wrappers> <output folder>
"""
import pathlib
import sys

import numpy as np
import onnx
from onnx import TensorProto as T, helper as h, numpy_helper as nh

source, out = map(pathlib.Path, sys.argv[1:])
for name in ["short0", "short1", "short2", "short3", "decoder"]:
    model = onnx.load(str(source / f"{name}.onnx"))
    graph = model.graph
    k = next(i for i, n in enumerate(graph.node) if n.op_type == "EPContext")
    part = graph.node[k]
    known = {v.name: v.type.tensor_type for v in [*graph.value_info, *graph.input, *graph.output]}
    nodes = []
    for i, given in enumerate(part.input):
        graph.initializer.append(nh.from_array(np.array((i + 1) * 0.1, np.float32), f"w{i}"))
        nodes += [h.make_node("Cast", [given], [f"f{i}"], to=T.FLOAT), h.make_node("ReduceMean", [f"f{i}"], [f"m{i}"], keepdims=0), h.make_node("Mul", [f"m{i}", f"w{i}"], [f"p{i}"])]
    nodes.append(h.make_node("Sum", [f"p{i}" for i in range(len(part.input))], ["sum"]))
    for i, made in enumerate(part.output):
        shape = [d.dim_value for d in known[made].shape.dim]
        graph.initializer.append(nh.from_array(np.array(shape, np.int64), f"s{i}"))
        nodes += [h.make_node("Expand", ["sum", f"s{i}"], [f"e{i}"]), h.make_node("Cast", [f"e{i}"], [made], to=known[made].elem_type)]
    whole = [*graph.node[:k], *nodes, *graph.node[k + 1:]]
    del graph.node[:]
    graph.node.extend(whole)
    del model.opset_import[:]
    model.opset_import.append(h.make_opsetid("", 21))
    onnx.checker.check_model(model)
    onnx.save(model, str(out / f"{name}.onnx"))
