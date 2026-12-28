"""Writes the small ONNX files that tell ONNX Runtime how to run the video model's precompiled Snapdragon parts.

Shapes, types, scales and spill sizes are the ones the compiled files report for the two Hexagon v75 builds.
Usage: python make_wrappers.py <output folder>
"""
import pathlib
import sys

import onnx
from onnx import TensorProto as T, helper as h

DOMAIN = "com.microsoft"
DIM, WORDS = 2048, 128
# folder: points, width, height, spill size for the painter and for the decoder
CLIPS = {"short": (1536, 768, 512, 280363008, 461504512), "long": (2560, 512, 320, 640942080, 271319040)}


def part(name, inputs, outputs, spill):
    return h.make_node("EPContext", inputs, outputs, name=name, domain=DOMAIN, main_context=1, embed_mode=0,
                       ep_cache_context=name + ".bin", source="Qnn", partition_name=name, ep_sdk_version="2.50.0", max_size=spill)


def save(path, name, nodes, inputs, outputs, values=(), constants=()):
    graph = h.make_graph(nodes, name, inputs, outputs, constants, value_info=values)
    model = h.make_model(graph, opset_imports=[h.make_opsetid("", 21), h.make_opsetid(DOMAIN, 1)], ir_version=10)
    onnx.save(model, path)


def painter(path, tokens, spill):
    given = {"latent": [tokens, 128], "t_freq": [tokens, 256], "caption": [WORDS, 4096], "mask": [1, WORDS],
             "cos": [tokens, DIM // 2], "sin": [tokens, DIM // 2]}
    half = {"x0": [tokens, DIM], "x1": [tokens, DIM], "x2": [tokens, DIM], "emb": [tokens, DIM], "tmod": [tokens, 6 * DIM],
            "context": [WORDS, DIM], "change_h": [tokens, 128], **{k + "_h": s for k, s in given.items()}}
    nodes = [h.make_node("Cast", [k], [k + "_h"], to=T.FLOAT16) for k in given]
    nodes += [
        part("ltxv_chunk0", ["latent_h", "t_freq_h", "caption_h", "cos_h", "sin_h", "mask_h"], ["emb", "tmod", "context", "x0"], spill),
        part("ltxv_chunk1", ["tmod", "x0", "cos_h", "sin_h", "context", "mask_h"], ["x1"], spill),
        part("ltxv_chunk2", ["tmod", "x1", "cos_h", "sin_h", "context", "mask_h"], ["x2"], spill),
        part("ltxv_chunk3", ["tmod", "x2", "cos_h", "sin_h", "context", "mask_h", "emb"], ["change_h"], spill),
        h.make_node("Cast", ["change_h"], ["change"], to=T.FLOAT),
    ]
    save(path, "painter", nodes, [h.make_tensor_value_info(k, T.FLOAT, s) for k, s in given.items()],
         [h.make_tensor_value_info("change", T.FLOAT, [tokens, 128])],
         [h.make_tensor_value_info(k, T.FLOAT16, s) for k, s in half.items()])


def decoder(path, width, height, spill):
    # name: shape, scale, zero point. QNN's offset is the zero point with its sign turned round.
    tensors = {"z": ([1, 128, 4, height // 32, width // 32], 3.97490403e-05, 30311), "temb": ([1], 7.629511174e-07, 0),
               "video": ([1, 3, 25, height, width], 4.276958862e-05, 32728)}
    constants, values = [], []
    for k, (shape, scale, zero) in tensors.items():
        constants += [h.make_tensor(k + "_scale", T.FLOAT, [], [scale]), h.make_tensor(k + "_zero", T.UINT16, [], [zero])]
        values.append(h.make_tensor_value_info(k + "_q", T.UINT16, shape))
    nodes = [h.make_node("QuantizeLinear", [k, k + "_scale", k + "_zero"], [k + "_q"]) for k in ("z", "temb")]
    nodes.append(part(f"ltxv_vae_{width}x{height}x25", ["z_q", "temb_q"], ["video_q"], spill))
    nodes.append(h.make_node("DequantizeLinear", ["video_q", "video_scale", "video_zero"], ["video"]))
    save(path, "decoder", nodes, [h.make_tensor_value_info(k, T.FLOAT, tensors[k][0]) for k in ("z", "temb")],
         [h.make_tensor_value_info("video", T.FLOAT, tensors["video"][0])], values, constants)


if __name__ == "__main__":
    for folder, (points, width, height, painter_spill, decoder_spill) in CLIPS.items():
        out = pathlib.Path(sys.argv[1], folder)
        out.mkdir(parents=True, exist_ok=True)
        painter(str(out / "painter.onnx"), points, painter_spill)
        decoder(str(out / "decoder.onnx"), width, height, decoder_spill)
