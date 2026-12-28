"""Writes the small ONNX files that tell ONNX Runtime how to run the video model's precompiled Snapdragon parts.

Shapes, types and scales are the ones the compiled files report for the two Hexagon v73 builds.
Usage: python make_video_wrappers.py <output folder>
"""
import pathlib
import sys

import onnx
from onnx import TensorProto as T, helper as h

DOMAIN = "com.microsoft"
DIM, WORDS = 2048, 128
PAINTERS = {"short": 640, "long": 2560}  # file name: points
WIDTH, HEIGHT = 512, 320


# The parts could share working memory through a "max_size" here, but the runtime refused to load them that way when tried on a PC.
def part(name, file, inputs, outputs):
    return h.make_node("EPContext", inputs, outputs, name=name, domain=DOMAIN, main_context=1, embed_mode=0,
                       ep_cache_context=file + ".bin", source="Qnn", partition_name=name, ep_sdk_version="2.50.0")


def save(path, name, nodes, inputs, outputs, values=(), constants=()):
    graph = h.make_graph(nodes, name, inputs, outputs, constants, value_info=values)
    model = h.make_model(graph, opset_imports=[h.make_opsetid("", 21), h.make_opsetid(DOMAIN, 1)], ir_version=10)
    onnx.save(model, path)


def painter(folder, name, tokens):
    given = {"latent": [tokens, 128], "t_freq": [tokens, 256], "caption": [WORDS, 4096], "mask": [1, WORDS],
             "cos": [tokens, DIM // 2], "sin": [tokens, DIM // 2]}
    half = {"x0": [tokens, DIM], "x1": [tokens, DIM], "x2": [tokens, DIM], "emb": [tokens, DIM], "tmod": [tokens, 6 * DIM],
            "context": [WORDS, DIM], "change_h": [tokens, 128], **{k + "_h": s for k, s in given.items()}}
    middle = ["cos_h", "sin_h", "context", "mask_h"]
    parts = [(["latent_h", "t_freq_h", "caption_h", "cos_h", "sin_h", "mask_h"], ["emb", "tmod", "context", "x0"]),
             (["tmod", "x0", *middle], ["x1"]), (["tmod", "x1", *middle], ["x2"]), (["tmod", "x2", *middle, "emb"], ["change_h"])]

    def write(file, chosen):
        """Numbers from outside arrive full size and are halved here. What one part hands the next stays halved."""
        needed = [n for i in chosen for n in parts[i][0]]
        made = [n for i in chosen for n in parts[i][1]]
        nodes = [h.make_node("Cast", [k], [k + "_h"], to=T.FLOAT16) for k in given if k + "_h" in needed]
        nodes += [part(f"ltxv_chunk{i}", f"{name}{i}", *parts[i]) for i in chosen]
        inputs = [h.make_tensor_value_info(k, T.FLOAT, s) for k, s in given.items() if k + "_h" in needed]
        inputs += [h.make_tensor_value_info(k, T.FLOAT16, half[k]) for k in dict.fromkeys(needed) if not k.endswith("_h") and k not in made]
        if 3 in chosen:
            nodes.append(h.make_node("Cast", ["change_h"], ["change"], to=T.FLOAT))
            outputs = [h.make_tensor_value_info("change", T.FLOAT, [tokens, 128])]
        else:
            outputs = [h.make_tensor_value_info(k, T.FLOAT16, half[k]) for k in made]
        outside = {v.name for v in inputs + outputs}
        values = [h.make_tensor_value_info(k, T.FLOAT16, half[k]) for k in dict.fromkeys(needed + made) if k not in outside]
        save(str(folder / f"{file}.onnx"), "painter", nodes, inputs, outputs, values)

    if name == "short":
        write(name, range(4))
    for i in range(4):
        write(f"{name}{i}", [i])


def decoder(path, width, height):
    # name: shape, scale, zero point. QNN's offset is the zero point with its sign turned round.
    tensors = {"z": ([1, 128, 4, height // 32, width // 32], 3.97490403e-05, 30311), "temb": ([1], 7.629511174e-07, 0),
               "video": ([1, 3, 25, height, width], 4.276958862e-05, 32728)}
    constants, values = [], []
    for k, (shape, scale, zero) in tensors.items():
        constants += [h.make_tensor(k + "_scale", T.FLOAT, [], [scale]), h.make_tensor(k + "_zero", T.UINT16, [], [zero])]
        values.append(h.make_tensor_value_info(k + "_q", T.UINT16, shape))
    nodes = [h.make_node("QuantizeLinear", [k, k + "_scale", k + "_zero"], [k + "_q"]) for k in ("z", "temb")]
    nodes.append(part(f"ltxv_vae_{width}x{height}x25", "decoder", ["z_q", "temb_q"], ["video_q"]))
    nodes.append(h.make_node("DequantizeLinear", ["video_q", "video_scale", "video_zero"], ["video"]))
    save(path, "decoder", nodes, [h.make_tensor_value_info(k, T.FLOAT, tensors[k][0]) for k in ("z", "temb")],
         [h.make_tensor_value_info("video", T.FLOAT, tensors["video"][0])], values, constants)


if __name__ == "__main__":
    out = pathlib.Path(sys.argv[1])
    out.mkdir(parents=True, exist_ok=True)
    for name, points in PAINTERS.items():
        painter(out, name, points)
    decoder(str(out / "decoder.onnx"), WIDTH, HEIGHT)
