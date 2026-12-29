"""Writes the small ONNX files that tell ONNX Runtime how to run the video model's precompiled Snapdragon parts.

Shapes, types and scales are the ones the compiled files report for the two Hexagon v73 builds.
Usage: python make_video_wrappers.py <output folder> [<folder with the .bin files, to check the names against>]
"""
import pathlib
import struct
import sys

import onnx
from onnx import TensorProto as T, helper as h

DOMAIN = "com.microsoft"
DIM, WORDS = 2048, 128
PAINTERS = {"short": 640, "long": 2560}  # file name: points
WIDTH, HEIGHT = 512, 320
# What goes in and out of each compiled painter part, by the names the compiled files use.
PARTS = [(["latent", "t_freq", "caption", "cos", "sin", "mask"], ["emb", "tmod", "context", "x"]),
         (["tmod", "x", "cos", "sin", "context", "mask"], ["x_out"]),
         (["tmod", "x", "cos", "sin", "context", "mask"], ["x_out"]),
         (["tmod", "x", "cos", "sin", "context", "mask", "emb"], ["out"])]


# The parts could share working memory through a "max_size" here, but the runtime refused to load them that way when tried on a PC.
def part(name, file, inputs, outputs):
    return h.make_node("EPContext", inputs, outputs, name=name, domain=DOMAIN, main_context=1, embed_mode=0,
                       ep_cache_context=file + ".bin", source="Qnn", partition_name=name, ep_sdk_version="2.50.0")


def save(path, name, nodes, inputs, outputs, values=(), constants=()):
    graph = h.make_graph(nodes, name, inputs, outputs, constants, value_info=values)
    model = h.make_model(graph, opset_imports=[h.make_opsetid("", 21), h.make_opsetid(DOMAIN, 1)], ir_version=10)
    onnx.save(model, path)


def painter(folder, name, tokens):
    """One file for each part. The Android runtime finds a part's tensors by name, so inside they carry the compiled names."""
    full = {"latent": [tokens, 128], "t_freq": [tokens, 256], "caption": [WORDS, 4096], "mask": [1, WORDS],
            "cos": [tokens, DIM // 2], "sin": [tokens, DIM // 2]}
    half = {"x": [tokens, DIM], "x_out": [tokens, DIM], "emb": [tokens, DIM], "tmod": [tokens, 6 * DIM],
            "context": [WORDS, DIM], "out": [tokens, 128]}
    for i, (inputs, outputs) in enumerate(PARTS):
        # Numbers from outside arrive full size and are halved here. What one part hands the next stays halved.
        nodes = [h.make_node("Cast", [k + "_full"], [k], to=T.FLOAT16) for k in inputs if k in full]
        nodes.append(part(f"ltxv_chunk{i}", f"{name}{i}", inputs, outputs))
        given = [h.make_tensor_value_info(k + "_full", T.FLOAT, full[k]) if k in full else h.make_tensor_value_info(k, T.FLOAT16, half[k]) for k in inputs]
        values = [h.make_tensor_value_info(k, T.FLOAT16, full[k]) for k in inputs if k in full]
        if outputs == ["out"]:
            nodes.append(h.make_node("Cast", ["out"], ["change"], to=T.FLOAT))
            values.append(h.make_tensor_value_info("out", T.FLOAT16, half["out"]))
            results = [h.make_tensor_value_info("change", T.FLOAT, half["out"])]
        else:
            results = [h.make_tensor_value_info(k, T.FLOAT16, half[k]) for k in outputs]
        save(str(folder / f"{name}{i}.onnx"), "painter", nodes, given, results, values)


def decoder(path, width, height):
    # name: shape, scale, zero point. QNN's offset is the zero point with its sign turned round.
    tensors = {"z": ([1, 128, 4, height // 32, width // 32], 3.97490403e-05, 30311), "temb": ([1], 7.629511174e-07, 0),
               "video": ([1, 3, 25, height, width], 4.276958862e-05, 32728)}
    constants, values = [], []
    for k, (shape, scale, zero) in tensors.items():
        constants += [h.make_tensor(k + "_scale", T.FLOAT, [], [scale]), h.make_tensor(k + "_zero", T.UINT16, [], [zero])]
        values.append(h.make_tensor_value_info(k, T.UINT16, shape))
    nodes = [h.make_node("QuantizeLinear", [k + "_full", k + "_scale", k + "_zero"], [k]) for k in ("z", "temb")]
    nodes.append(part(f"ltxv_vae_{width}x{height}x25", "decoder", ["z", "temb"], ["video"]))
    nodes.append(h.make_node("DequantizeLinear", ["video", "video_scale", "video_zero"], ["video_full"]))
    save(path, "decoder", nodes, [h.make_tensor_value_info(k + "_full", T.FLOAT, tensors[k][0]) for k in ("z", "temb")],
         [h.make_tensor_value_info("video_full", T.FLOAT, tensors["video"][0])], values, constants)


def compiled_names(path):
    """The tensor names in a compiled file: text with its length in front, near the start. They are stored last to first."""
    with open(path, "rb") as f:
        data = f.read(4096)
    found = []
    for i in range(0, len(data) - 8, 4):
        n = struct.unpack_from("<I", data, i)[0]
        text = data[i + 4:i + 4 + n]
        if 1 <= n < 80 and i + 5 + n < len(data) and data[i + 4 + n] == 0 and all(33 <= c < 127 for c in text):
            found.append(text.decode())
    return found[::-1]


def check(folder, compiled):
    """The runtime refuses a part when a name differs."""
    for path in sorted(folder.glob("*.onnx")):
        node = next(n for n in onnx.load(str(path)).graph.node if n.op_type == "EPContext")
        file = next(a.s.decode() for a in node.attribute if a.name == "ep_cache_context")
        names = compiled_names(compiled / file)
        wanted = [*node.input, *node.output]
        # The graph's own name comes after its tensors.
        real = names[:names.index(node.name)]
        real = [n for n in real if (len(n) > 1 and not n.startswith("v2.")) or n in ("x", "z")]
        print(path.name, "matches" if real == wanted else f"DIFFERS: {real} is not {wanted}")


if __name__ == "__main__":
    out = pathlib.Path(sys.argv[1])
    out.mkdir(parents=True, exist_ok=True)
    for name, points in PAINTERS.items():
        painter(out, name, points)
    decoder(str(out / "decoder.onnx"), WIDTH, HEIGHT)
    if len(sys.argv) > 2:
        check(out, pathlib.Path(sys.argv[2]))
